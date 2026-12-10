"""
G1 (TH2): người chưa nhận ra mặt đi qua ROI nhanh (Early Exit) hoặc biến mất trong ROI trước khi xác thực xong ->
cảnh báo người lạ với lý do "Đi qua nhanh, chưa kịp xác thực" (ngoài giờ: PERSON_INTRUSION, cùng lý do).
- Đã nhận ra mặt, đang chờ backend xét quyền -> KHÔNG phát cảnh báo "đi qua nhanh" (giữ logic chờ / fail-closed cũ).
- Sau cảnh báo "đi qua nhanh", track còn trong khung và nhận ra mặt -> IDENTITY_UPDATE cùng roi_session_id.
"""
from src.core.entity import BoundingBox, FaceDetectionResult, Point
from src.core.frame_analysis_engine import FAST_PASS_REASON, FrameAnalysisEngine, TRACK_COASTING_SECONDS

# current_time ~ 0 -> 07:00 giờ Việt Nam (trong giờ hoạt động với khung ngoài giờ mặc định 22:00–06:00)
CAM = "CAM-G1"
ROI = [Point(200, 100), Point(400, 100), Point(400, 300), Point(200, 300)]
LEFT = BoundingBox(50, 150, 100, 250)      # chân (75, 250): ngoài ROI, bên trái
INSIDE = BoundingBox(270, 150, 330, 250)   # chân (300, 250): trong ROI
RIGHT = BoundingBox(450, 150, 500, 250)    # chân (475, 250): ngoài ROI, bên phải


def _engine(**kw):
    return FrameAnalysisEngine(
        access_grace_period=1.5,
        unknown_alert_cooldown=30.0,
        unauthorized_alert_cooldown=30.0,
        camera_unknown_min_interval=3.0,
        **kw,
    )


def _step(engine, t, tracks):
    _, alerts, _ = engine.process_frame(
        detected_tracks=tracks, roi_polygon=ROI, camera_code=CAM, current_time=t, area_name="Phòng Lab"
    )
    return alerts


def _face(t, code, authorized, checked=True):
    return FaceDetectionResult(
        bbox=BoundingBox(60, 155, 80, 175), score=0.7, matched_code=code, matched_name=f"Người {code}",
        is_authorized=authorized, access_checked=checked, matched_at=t, seen_at=t,
    )


def _fast_pass(engine, tid=1):
    assert _step(engine, 0.0, [(tid, LEFT)]) == []
    assert _step(engine, 0.1, [(tid, INSIDE)]) == []
    return _step(engine, 0.4, [(tid, RIGHT)])


def test_early_exit_unknown_has_fast_pass_reason():
    engine = _engine()
    alerts = _fast_pass(engine)
    assert [a.event_type for a in alerts] == ["UNKNOWN_PERSON"]
    assert alerts[0].details == f"[UNKNOWN_PERSON] Lý do: {FAST_PASS_REASON}\nVị trí: Phòng Lab"
    assert alerts[0].roi_session_id
    assert FAST_PASS_REASON == "Đi qua nhanh, chưa kịp xác thực"


def test_early_exit_after_hours_is_intrusion_with_same_reason():
    engine = _engine(after_hour_start="00:00", after_hour_end="23:59")
    alerts = _fast_pass(engine)
    assert [a.event_type for a in alerts] == ["PERSON_INTRUSION"]
    assert alerts[0].details == f"[PERSON_INTRUSION] Lý do: {FAST_PASS_REASON}\nVị trí: Phòng Lab"


def test_vanished_in_roi_has_fast_pass_reason():
    engine = _engine()
    _step(engine, 0.0, [(1, INSIDE)])
    _step(engine, 0.3, [(1, INSIDE)])
    alerts = _step(engine, 0.3 + TRACK_COASTING_SECONDS + 0.1, [])
    assert [a.event_type for a in alerts] == ["UNKNOWN_PERSON"]
    assert f"Lý do: {FAST_PASS_REASON}" in alerts[0].details


def test_identified_waiting_backend_is_not_a_fast_pass():
    engine = _engine()
    _step(engine, 0.0, [(1, LEFT)])
    engine.associate_face(1, _face(0.0, "SV-001", authorized=False, checked=False))
    _step(engine, 0.1, [(1, INSIDE)])
    alerts = _step(engine, 0.4, [(1, RIGHT)])
    assert alerts == []
    assert not any(FAST_PASS_REASON in a.details for a in alerts)


def test_identity_update_authorized_after_fast_pass():
    engine = _engine()
    alerts = _fast_pass(engine)
    session = alerts[0].roi_session_id
    engine.associate_face(1, _face(0.5, "SV-001", authorized=True))
    alerts = _step(engine, 0.5, [(1, RIGHT)])
    assert [a.event_type for a in alerts] == ["IDENTITY_UPDATE"]
    assert alerts[0].identity_outcome == "AUTHORIZED"
    assert alerts[0].roi_session_id == session
    assert alerts[0].user_code == "SV-001"


def test_identity_update_unauthorized_after_fast_pass():
    engine = _engine()
    alerts = _fast_pass(engine)
    session = alerts[0].roi_session_id
    engine.associate_face(1, _face(0.5, "SV-002", authorized=False))
    alerts = _step(engine, 0.5, [(1, RIGHT)])
    assert [a.event_type for a in alerts] == ["IDENTITY_UPDATE"]
    assert alerts[0].identity_outcome == "UNAUTHORIZED"
    assert alerts[0].roi_session_id == session
    # Một lượt vào chỉ một cảnh báo: frame sau không phát thêm UNAUTHORIZED_PERSON
    assert _step(engine, 0.6, [(1, RIGHT)]) == []
