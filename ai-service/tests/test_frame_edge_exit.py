"""
Luật ra ở mép khung (CAM-005 16/12): người A đi ra mép phải khung đúng lúc người B đi vào ở chỗ đó.
Track của A mất dấu khi đang ra mép -> track mới của B không được kế thừa danh tính, cờ cảnh báo người lạ
hay anchor cooldown của A theo vị trí; B được xác thực và cảnh báo như người mới.
Người đứng yên ở mép mà ByteTrack đổi id thì vẫn kế thừa như cũ.
"""
from src.core.entity import BoundingBox, FaceDetectionResult
from src.core.frame_analysis_engine import FrameAnalysisEngine

FRAME = (854, 480)
CAM = "CAM-005"
EDGE_BOX = BoundingBox(760, 100, 852, 400)  # chạm mép phải (854 - 3% = 828)


def _engine():
    return FrameAnalysisEngine(unknown_alert_cooldown=30.0, camera_unknown_min_interval=3.0)


def _run(engine, tracks, t):
    _, alerts, _ = engine.process_frame(detected_tracks=tracks, camera_code=CAM, current_time=t, frame_size=FRAME)
    return alerts


def _unknown(alerts):
    return [(a.event_type, a.track_id) for a in alerts if a.event_type == "UNKNOWN_PERSON"]


def _walk_out_right(engine, track_id, t0):
    """A đi từ giữa phải ra sát mép phải trong 1 s (tâm dịch ~120 px)."""
    t = t0
    for x1 in (640, 670, 700, 730, 760):
        _run(engine, [(track_id, BoundingBox(x1, 100, min(852, x1 + 92), 400))], t)
        t = round(t + 0.2, 2)
    return t


def _alerted_stranger(engine):
    """A đứng ở x=640 tới khi bị cảnh báo người lạ (hết thời gian chờ xác thực 1.5 s)."""
    for t in (0.0, 0.5, 1.0):
        _run(engine, [(1, BoundingBox(640, 100, 732, 400))], t)
    assert _unknown(_run(engine, [(1, BoundingBox(640, 100, 732, 400))], 1.5)) == [("UNKNOWN_PERSON", 1)]


def test_new_track_at_edge_after_exit_does_not_inherit_unknown_alert():
    engine = _engine()
    _alerted_stranger(engine)
    t = _walk_out_right(engine, 1, 2.2)
    assert engine.active_tracks[1].alert_unknown_sent is True

    # A ra khỏi khung, B đi vào đúng chỗ đó với track id mới
    assert _unknown(_run(engine, [(2, EDGE_BOX)], t)) == []
    assert engine.active_tracks[1].exited_frame_edge is True
    b = engine.active_tracks[2]
    assert b.alert_unknown_sent is False
    assert b.unknown_verdict_session_id is None

    # Hết thời gian chờ xác thực -> B bị cảnh báo người lạ riêng (không bị anchor của A chặn)
    alerts = []
    for step in range(1, 15):
        alerts += _unknown(_run(engine, [(2, EDGE_BOX)], round(t + 0.2 * step, 2)))
    assert alerts == [("UNKNOWN_PERSON", 2)]


def test_new_track_at_edge_after_exit_does_not_inherit_identity():
    engine = _engine()
    face = FaceDetectionResult(
        bbox=BoundingBox(650, 110, 700, 160), score=0.9, matched_code="USER_A", matched_name="A",
        is_authorized=True, access_checked=True, matched_at=0.0,
    )
    engine.associate_face(1, face)
    t = _walk_out_right(engine, 1, 0.0)
    assert engine.active_tracks[1].face_info.matched_code == "USER_A"

    _run(engine, [(2, EDGE_BOX)], t)
    b = engine.active_tracks[2]
    assert not (b.face_detected and b.face_info and b.face_info.matched_code)
    assert b.security_display_state != "AUTHORIZED"


def test_id_switch_while_standing_at_edge_still_inherits():
    engine = _engine()
    for t in (0.0, 0.5, 1.0):
        _run(engine, [(1, EDGE_BOX)], t)
    assert _unknown(_run(engine, [(1, EDGE_BOX)], 1.5)) == [("UNKNOWN_PERSON", 1)]

    # Đứng yên ở mép, ByteTrack đổi id -> cùng một người, giữ cooldown
    assert _unknown(_run(engine, [(2, EDGE_BOX)], 2.2)) == []
    assert engine.active_tracks[2].alert_unknown_sent is True
    for step in range(1, 15):
        assert _unknown(_run(engine, [(2, EDGE_BOX)], round(2.2 + 0.2 * step, 2))) == []


def test_exit_at_edge_is_cleared_when_same_track_returns():
    engine = _engine()
    t = _walk_out_right(engine, 1, 0.0)
    _run(engine, [], t)
    assert engine.active_tracks[1].exited_frame_edge is True
    _run(engine, [(1, EDGE_BOX)], round(t + 0.2, 2))
    assert engine.active_tracks[1].exited_frame_edge is False


# ---------------------------------------------------------------- đủ 4 mép
def _walk(engine, track_id, boxes, t0=0.0, dt=0.2):
    t = t0
    for box in boxes:
        _run(engine, [(track_id, box)], t)
        t = round(t + dt, 2)
    return t


def _lost_exited(boxes):
    engine = _engine()
    t = _walk(engine, 1, boxes)
    _run(engine, [], t)
    return engine.active_tracks[1].exited_frame_edge


def test_exit_through_left_edge_is_detected():
    assert _lost_exited([BoundingBox(x, 100, x + 92, 400) for x in (160, 120, 80, 40, 2)]) is True


def test_exit_through_top_edge_is_detected():
    # Người đi lên cao dần khỏi khung (đỉnh bbox chạm mép trên, tâm dịch lên)
    assert _lost_exited([BoundingBox(300, y, 360, y + 160) for y in (90, 60, 30, 10, 1)]) is True


def test_exit_through_bottom_edge_is_detected():
    # Người đi xuống đáy khung (chân chạm mép dưới 480, tâm dịch xuống)
    assert _lost_exited([BoundingBox(300, y, 400, y + 200) for y in (200, 230, 260, 275, 279)]) is True


def test_standing_at_bottom_or_top_edge_is_not_an_exit():
    assert _lost_exited([BoundingBox(300, 280, 400, 479)] * 5) is False
    assert _lost_exited([BoundingBox(300, 1, 360, 161)] * 5) is False


def test_moving_away_from_the_edge_is_not_an_exit():
    # Chân vẫn chạm đáy khung nhưng tâm đang dịch lên (người đứng thẳng dậy / lùi ra xa)
    assert _lost_exited([BoundingBox(300, y, 400, 479) for y in (300, 290, 280, 270, 260)]) is False
