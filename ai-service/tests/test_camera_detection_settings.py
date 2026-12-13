"""
V178: cài đặt phát hiện theo từng camera (Backend gửi trong mục "detection" của payload campus/edge/config/cameras/{code}).
Thay cho việc AI tự suy chế độ từ loại camera / cấp khu vực.
"""
import json
from datetime import datetime, timedelta, timezone
from unittest.mock import MagicMock, patch

import numpy as np

from src.core.entity import BoundingBox, MotionResult, Point, RoiPolygonConfig
from src.core.frame_analysis_engine import FrameAnalysisEngine
from src.core.alert_gate import AlertGate
from src.pipeline.detection_settings import DetectionSettings, parse_detection_settings
from src.pipeline.video_pipeline import VideoPipeline

VN_TZ = timezone(timedelta(hours=7))


def _ts(hour: int) -> float:
    return datetime(2026, 12, 11, hour, 0, 0, tzinfo=VN_TZ).timestamp()


# ---------------------------------------------------------------------------
# Đọc payload
# ---------------------------------------------------------------------------

def test_parse_full_payload():
    d, errors = parse_detection_settings({
        "day_enabled": False, "night_enabled": True, "unknown_alert_enabled": False,
        "unauthorized_alert_enabled": True, "intrusion_alert_enabled": True,
        "suspicious_motion_enabled": False, "liveness_mode": "ENFORCE", "area_public": True,
    })
    assert errors == []
    assert not d.day_enabled and not d.suspicious_motion_enabled
    assert d.liveness_mode == "enforce" and d.area_public is True
    assert d.alert_gate() == AlertGate(unknown=False, unauthorized=True, intrusion=True, suspicious_motion=False)


def test_parse_bad_values_are_skipped_not_fatal():
    d, errors = parse_detection_settings({"day_enabled": "yes", "liveness_mode": "maybe", "suspicious_motion_enabled": False})
    assert len(errors) == 2
    assert d.day_enabled is True            # giữ mặc định
    assert d.liveness_mode is None          # theo .env của edge
    assert d.suspicious_motion_enabled is False


def test_shadow_is_not_a_per_camera_mode():
    """Chỉ ghi log không còn tồn tại: giá trị shadow bị từ chối ở parser theo camera."""
    d, errors = parse_detection_settings({"liveness_mode": "shadow"})
    assert d.liveness_mode is None
    assert len(errors) == 1


def test_parse_never_disables_both_periods():
    d, errors = parse_detection_settings({"day_enabled": False, "night_enabled": False})
    assert d.night_enabled is True
    assert errors


def test_missing_or_invalid_section():
    assert parse_detection_settings(None) == (None, [])
    d, errors = parse_detection_settings("x")
    assert d is None and errors


def test_default_before_backend_runs_always_and_alerts_all_but_tailgating():
    """V186: chưa nhận cài đặt -> chạy cả ngày lẫn đêm, bật mọi loại cảnh báo trừ tailgating."""
    d = DetectionSettings()
    assert d.always_on
    assert d.alert_gate() == AlertGate(tailgating=False)


# ---------------------------------------------------------------------------
# Engine: chính sách cảnh báo
# ---------------------------------------------------------------------------

POLY = RoiPolygonConfig(label="Cua Lab 1", vertices=[Point(0.4, 0.4), Point(0.6, 0.4), Point(0.6, 0.6), Point(0.4, 0.6)])
INSIDE = BoundingBox(450, 400, 550, 550, confidence=0.9)


def _stranger_alerts(engine):
    kwargs = dict(roi_polygons=[POLY], camera_code="CAM-T", frame_size=(1000, 1000))
    engine.process_frame(detected_tracks=[(7, INSIDE)], current_time=100.0, **kwargs)
    persons, alerts, _ = engine.process_frame(detected_tracks=[(7, INSIDE)], current_time=102.5, **kwargs)
    return persons[0], alerts


def test_unknown_alert_disabled_for_camera():
    engine = FrameAnalysisEngine(unknown_alert_cooldown=30.0)
    engine.is_after_hours = lambda *_: False
    engine.alert_gate = AlertGate(unknown=False)
    person, alerts = _stranger_alerts(engine)
    assert alerts == []
    assert person.security_display_state != "UNKNOWN"


def test_unknown_alert_enabled_still_alerts():
    engine = FrameAnalysisEngine(unknown_alert_cooldown=30.0)
    engine.is_after_hours = lambda *_: False
    engine.alert_gate = AlertGate()
    _, alerts = _stranger_alerts(engine)
    assert [a.event_type for a in alerts] == ["UNKNOWN_PERSON"]


def test_stranger_alert_follows_switch_only():
    """V186: cảnh báo người lạ chỉ theo công tắc của camera, khu công cộng không còn được miễn."""
    engine = FrameAnalysisEngine(unknown_alert_cooldown=30.0)
    engine.is_after_hours = lambda *_: False
    assert engine._stranger_alert_allowed(after_hours=False) is True
    engine.alert_gate = AlertGate(unknown=False)
    assert engine._stranger_alert_allowed(after_hours=False) is False
    engine.alert_gate = AlertGate(intrusion=False)
    assert engine._stranger_alert_allowed(after_hours=True) is False
    assert engine._violation_alert_allowed(after_hours=True) is False
    assert engine._violation_alert_allowed(after_hours=False) is True


# ---------------------------------------------------------------------------
# Pipeline: lịch hoạt động, chuyển động lạ, chống giả mạo
# ---------------------------------------------------------------------------

def _pipeline(is_public=False):
    with patch("src.core.shared_face_cache.SharedFaceCache._refresh_cache_via_api", return_value=False):
        p = VideoPipeline(camera_code="CAM-DETECT-TEST", after_hour_start="22:00", after_hour_end="06:00",
                          enable_motion_gating=True)
    p.face_matcher.is_camera_public = MagicMock(return_value=is_public)
    p.face_matcher.get_camera_area_name = MagicMock(return_value="Phòng test")
    p.face_matcher.match_face = MagicMock(return_value=None)
    p.face_matcher.get_cached_access = MagicMock(return_value=None)
    p.motion_detector.detect = MagicMock(return_value=MotionResult(
        has_motion=True, has_motion_full=True, has_motion_roi=True, motion_area=5000,
        motion_boxes=[BoundingBox(100, 100, 220, 220)],
    ))
    p.human_detector.detect_and_track = MagicMock(return_value=[])
    p.face_detector.detect_best_face_in_crop = MagicMock(return_value=None)
    p.roi_polygon = [Point(50, 50), Point(600, 50), Point(600, 450), Point(50, 450)]
    p.io_executor = MagicMock()
    return p


FRAME = np.full((480, 640, 3), 120, dtype=np.uint8)


def test_day_disabled_restricted_camera_sleeps_in_daytime():
    p = _pipeline(is_public=False)
    p.apply_detection_settings(parse_detection_settings({"day_enabled": False, "night_enabled": True})[0])
    with patch("src.pipeline.video_pipeline.incident_recording_manager"):
        p.process_frame(FRAME, current_time=_ts(14))
    p.motion_detector.detect.assert_not_called()
    assert p._is_daytime_sleeping is True


def test_night_disabled_camera_sleeps_at_night_and_wakes_in_daytime():
    p = _pipeline(is_public=False)
    p.apply_detection_settings(parse_detection_settings({"day_enabled": True, "night_enabled": False})[0])
    with patch("src.pipeline.video_pipeline.incident_recording_manager"):
        p.process_frame(FRAME, current_time=_ts(23))
        p.motion_detector.detect.assert_not_called()
        p.process_frame(FRAME, current_time=_ts(14))
    p.motion_detector.detect.assert_called_once()


def test_public_camera_with_day_enabled_runs_in_daytime():
    """Loại camera không còn quyết định lịch: camera công cộng bật ban ngày thì AI chạy ban ngày."""
    p = _pipeline(is_public=True)
    p.apply_detection_settings(parse_detection_settings({"day_enabled": True, "night_enabled": True, "area_public": True})[0])
    with patch("src.pipeline.video_pipeline.incident_recording_manager"):
        p.process_frame(FRAME, current_time=_ts(14))
    p.motion_detector.detect.assert_called_once()


def test_public_camera_without_settings_runs_in_daytime():
    """V186: loại camera / khu công cộng không còn quyết định lịch; chưa có cài đặt thì AI chạy."""
    p = _pipeline(is_public=True)
    with patch("src.pipeline.video_pipeline.incident_recording_manager"):
        p.process_frame(FRAME, current_time=_ts(14))
    p.motion_detector.detect.assert_called_once()


def _suspicious(p):
    with patch("src.pipeline.video_pipeline.incident_recording_manager"):
        p.process_frame(FRAME, current_time=_ts(14))
        out = []
        for i in range(1, 12):
            _, _, alerts = p.process_frame(FRAME, current_time=_ts(14) + i * 0.4)
            out += [a for a in alerts if a.event_type == "SUSPICIOUS_MOVING_OBJECT"]
    return out


def test_suspicious_motion_follows_camera_switch():
    on = _pipeline()
    on.apply_detection_settings(parse_detection_settings({"suspicious_motion_enabled": True})[0])
    assert _suspicious(on)
    off = _pipeline()
    off.apply_detection_settings(parse_detection_settings({"suspicious_motion_enabled": False})[0])
    assert _suspicious(off) == []


def test_area_public_from_payload_overrides_db_list():
    p = _pipeline(is_public=False)
    p.apply_detection_settings(parse_detection_settings({"area_public": True})[0])
    assert p._is_area_public() is True
    assert p.face_matcher._camera_public_override["CAM-DETECT-TEST"] is True  # FaceMatcher dùng cho phân quyền


def test_liveness_mode_from_payload():
    p = _pipeline()
    p.face_liveness = MagicMock()
    p.apply_detection_settings(parse_detection_settings({"liveness_mode": "enforce"})[0])
    assert p.face_liveness_mode == "enforce"
    p.apply_detection_settings(parse_detection_settings({"liveness_mode": "off"})[0])
    assert p.face_liveness_mode == "off"


def test_face_matcher_public_override():
    from types import SimpleNamespace
    from src.core.face_matcher import FaceMatcher
    m = FaceMatcher.__new__(FaceMatcher)
    m.cache = SimpleNamespace(public_camera_codes={"CAM-2"})  # danh sách đọc từ DB
    m.set_camera_public("cam-1", True)
    assert m.is_camera_public("CAM-1") is True
    m.set_camera_public("CAM-2", False)
    assert m.is_camera_public("CAM-2") is False      # cờ Backend thắng danh sách DB
    m.set_camera_public("CAM-1", None)
    assert m.is_camera_public("CAM-1") is False


# ---------------------------------------------------------------------------
# Edge agent: nhận mục detection trong cấu hình camera
# ---------------------------------------------------------------------------

def test_edge_agent_applies_detection_to_worker():
    from src.integration.edge_agent import EdgeMqttAgent
    workers = []

    def factory(camera_code, rtsp_url, roi_geometry=None):
        w = MagicMock()
        w.camera_code, w.rtsp_url, w.is_running = camera_code, rtsp_url, True
        workers.append(w)
        return w

    agent = EdgeMqttAgent(mqtt_client_wrapper=MagicMock(), storage=MagicMock(), active_workers={}, worker_factory=factory)
    cfg = {"camera_code": "CAM-D1", "rtsp_url": "rtsp://10.0.0.1/live", "enabled": True,
           "detection": {"day_enabled": False, "suspicious_motion_enabled": False}}
    with patch.object(agent, "_sync_local_mediamtx_path", side_effect=lambda c, u: u):
        agent.handle_message("campus/edge/config/cameras/CAM-D1", json.dumps(cfg).encode("utf-8"))
        applied = workers[0].pipeline.apply_detection_settings.call_args[0][0]
        assert applied.day_enabled is False and applied.suspicious_motion_enabled is False

        # Gửi lại cấu hình (cùng nguồn) với cài đặt mới -> worker cũ nhận cài đặt mới, không tạo worker mới
        cfg["detection"] = {"day_enabled": True}
        agent.handle_message("campus/edge/config/cameras/CAM-D1", json.dumps(cfg).encode("utf-8"))
    assert len(workers) == 1
    assert workers[0].pipeline.apply_detection_settings.call_args[0][0].day_enabled is True


# ---------------------------------------------------------------------------
# V186: công tắc tổng "Chạy AI"
# ---------------------------------------------------------------------------

def test_ai_switch_off_sleeps_day_and_night():
    p = _pipeline(is_public=False)
    d, errors = parse_detection_settings({"ai_enabled": False, "day_enabled": True, "night_enabled": True})
    assert errors == []
    p.apply_detection_settings(d)
    with patch("src.pipeline.video_pipeline.incident_recording_manager"):
        p.process_frame(FRAME, current_time=_ts(14))
        p.process_frame(FRAME, current_time=_ts(23))
    p.motion_detector.detect.assert_not_called()
    assert p._is_daytime_sleeping is True


def test_ai_switch_off_allows_both_periods_off():
    d, errors = parse_detection_settings({"ai_enabled": False, "day_enabled": False, "night_enabled": False})
    assert errors == [] and not d.night_enabled and not d.always_on


def test_ai_switch_back_on_wakes_pipeline():
    p = _pipeline(is_public=False)
    p.apply_detection_settings(parse_detection_settings({"ai_enabled": False})[0])
    with patch("src.pipeline.video_pipeline.incident_recording_manager"):
        p.process_frame(FRAME, current_time=_ts(14))
        p.apply_detection_settings(parse_detection_settings({"ai_enabled": True})[0])
        p.process_frame(FRAME, current_time=_ts(14) + 1)
    p.motion_detector.detect.assert_called_once()
    assert p._is_daytime_sleeping is False
