"""
Cổng cảnh báo (core/alert_gate.py): nơi duy nhất quyết định loại cảnh báo được phát theo cài đặt phát hiện của camera.
Cờ khu công cộng chỉ còn tác dụng ở cổng dự phòng (edge chưa nhận cài đặt từ Backend).
"""
from unittest.mock import MagicMock

from src.core.alert_gate import AlertGate
from src.core.entity import SecurityAlertEvent
from src.core.frame_analysis_engine import FrameAnalysisEngine


def _alert(event_type):
    return SecurityAlertEvent(camera_code="CAM-G", event_type=event_type, track_id=1, confidence=0.9, details="")


def test_each_alert_type_follows_its_own_switch():
    pairs = [
        ("UNKNOWN_PERSON", "unknown", False),
        ("UNAUTHORIZED_PERSON", "unauthorized", False),
        ("PERSON_INTRUSION", "intrusion", True),
        ("ANIMAL_INTRUSION", "animal", False),
        ("SUSPICIOUS_MOVING_OBJECT", "suspicious_motion", False),
        ("TAILGATING_SUSPECTED", "tailgating", False),
    ]
    for event_type, switch, after_hours in pairs:
        assert AlertGate(**{switch: True}).allows(event_type, after_hours), event_type
        assert not AlertGate(**{switch: False}).allows(event_type, after_hours), event_type


def test_untoggled_types_always_pass():
    gate = AlertGate(unknown=False, unauthorized=False, intrusion=False, animal=False, disguised=False,
                     suspicious_motion=False, tailgating=False)
    for event_type in ("FACE_SPOOF", "IDENTITY_UPDATE", "AUTHORIZED_PERSON"):
        assert gate.allows(event_type, False)


def test_disguised_off_falls_back_to_stranger():
    assert AlertGate(disguised=False).resolve("DISGUISED_PERSON", after_hours=False) == "UNKNOWN_PERSON"
    assert AlertGate(disguised=False).resolve("DISGUISED_PERSON", after_hours=True) == "PERSON_INTRUSION"
    assert AlertGate(disguised=False, unknown=False).resolve("DISGUISED_PERSON", after_hours=False) is None
    # allows() chỉ đúng khi phát đúng loại đó: DISGUISED_PERSON bị tắt không lọt qua lưới cuối
    assert not AlertGate(disguised=False).allows("DISGUISED_PERSON", False)


def test_public_flag_only_matters_for_fallback_gate():
    backend = AlertGate()
    assert not backend.public_daytime_exempt(is_public_area=True, after_hours=False)
    assert backend.allows("UNKNOWN_PERSON", False, is_public_area=True)

    fallback = AlertGate.for_legacy(suspicious_motion=True)
    assert fallback.public_daytime_exempt(is_public_area=True, after_hours=False)
    assert not fallback.allows("UNKNOWN_PERSON", False, is_public_area=True)
    assert fallback.allows("PERSON_INTRUSION", True, is_public_area=True)
    assert not fallback.public_daytime_exempt(is_public_area=False, after_hours=False)


def test_engine_has_no_public_rule_once_backend_settings_arrive():
    engine = FrameAnalysisEngine()
    assert engine._stranger_alert_allowed(is_public_area=True, after_hours=False) is False   # cổng dự phòng
    engine.alert_gate = AlertGate(unknown=True)
    assert engine._stranger_alert_allowed(is_public_area=True, after_hours=False) is True
    engine.alert_gate = AlertGate(unauthorized=True)
    assert engine._violation_alert_allowed(after_hours=False) is True


def test_pipeline_final_net_drops_disallowed_alerts():
    from src.pipeline.video_pipeline import VideoPipeline

    pipe = MagicMock()
    pipe.alert_gate = AlertGate(animal=False, disguised=False)
    pipe.analysis_engine.is_after_hours = MagicMock(return_value=False)
    pipe._is_area_public = MagicMock(return_value=False)
    pipe.camera_code = "CAM-G"
    alerts = [_alert("ANIMAL_INTRUSION"), _alert("DISGUISED_PERSON"), _alert("UNKNOWN_PERSON"), _alert("FACE_SPOOF")]
    kept = VideoPipeline._gate_alerts(pipe, alerts, current_time=0.0)
    assert [a.event_type for a in kept] == ["UNKNOWN_PERSON", "FACE_SPOOF"]
