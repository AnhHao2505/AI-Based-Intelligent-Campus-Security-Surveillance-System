"""
Người chưa xác thực khuất sau lưng người khác (vẫn đang thấy) không bị chốt "Mất dấu trước khi xác thực" ngay:
chờ AI_OCCLUDED_VANISH_HOLD_SECONDS để người đó hiện lại / bộ phát hiện trà trộn kết luận (CAM-005 18/12).
"""
from src.config import settings
from src.core.entity import BoundingBox, Point
from src.core.frame_analysis_engine import FAST_PASS_REASON, FrameAnalysisEngine

CAM = "CAM-OCC"
ROI = [Point(100, 50), Point(500, 50), Point(500, 400), Point(100, 400)]
FRONT = BoundingBox(250, 100, 350, 360)
BACK = BoundingBox(275, 70, 335, 280)  # chân cao hơn người trước 80px: hai người đứng trước sau
AWAY = BoundingBox(420, 70, 480, 280)


def _engine():
    return FrameAnalysisEngine(
        max_inactive_seconds=6.0, access_grace_period=1.0, unknown_alert_cooldown=30.0,
        unauthorized_alert_cooldown=30.0, camera_unknown_min_interval=0.0,
    )


def _alerts_for(engine, t, tracks, tid):
    _, alerts, _ = engine.process_frame(detected_tracks=tracks, roi_polygon=ROI, camera_code=CAM,
                                        current_time=t, area_name="Phòng Họp")
    return [a for a in alerts if a.track_id == tid and a.event_type == "UNKNOWN_PERSON"]


def test_unverified_person_hidden_behind_visible_person_is_held_then_alerted():
    engine = _engine()
    hold = float(settings.AI_OCCLUDED_VANISH_HOLD_SECONDS)
    got = []
    for t in (0.0, 0.3):
        got += _alerts_for(engine, t, [(1, FRONT), (2, BACK)], 2)
    t = 0.6
    while t < 0.3 + hold - 0.2:
        got += _alerts_for(engine, t, [(1, FRONT)], 2)
        t += 0.3
    assert got == []
    late = []
    for t2 in (0.3 + hold + 0.2, 0.3 + hold + 0.5):
        late += _alerts_for(engine, t2, [(1, FRONT)], 2)
    assert len(late) == 1
    assert f"Lý do: {FAST_PASS_REASON}" in late[0].details


def test_unverified_person_vanishing_away_from_others_is_alerted_without_hold():
    engine = _engine()
    got = []
    for t in (0.0, 0.3):
        got += _alerts_for(engine, t, [(1, FRONT), (2, AWAY)], 2)
    for t in (0.6, 1.2, 1.8, 2.4):
        got += _alerts_for(engine, t, [(1, FRONT)], 2)
    assert len(got) == 1
    assert f"Lý do: {FAST_PASS_REASON}" in got[0].details

def test_hidden_person_reported_as_tailgating_during_hold_gets_no_stranger_alert():
    # Trong lúc giữ chờ, bộ phát hiện trà trộn phát SWALLOWED (pipeline gắn tailgating_alert_sent) -> không thêm UNKNOWN
    engine = _engine()
    got = []
    for t in (0.0, 0.3):
        got += _alerts_for(engine, t, [(1, FRONT), (2, BACK)], 2)
    t = 0.6
    while t < 6.0:
        if t >= 1.2:
            engine.active_tracks[2].tailgating_alert_sent = True
        got += _alerts_for(engine, t, [(1, FRONT)], 2)
        t = round(t + 0.3, 2)
    assert got == []

def test_new_track_replacing_a_tailgating_track_is_not_alerted_as_stranger_in_the_same_frame():
    # 18/12 CAM-005: #66 đã bị báo TAILGATING, hiện lại thành #68 (gộp track) -> cùng frame engine chốt UNKNOWN_PERSON
    # vì cờ trà trộn chỉ được pipeline chép sang #68 sau khi engine chạy xong
    engine = _engine()
    got = []
    for t in (0.0, 0.3):
        got += _alerts_for(engine, t, [(1, FRONT), (2, BACK)], 2)
    engine.active_tracks[2].tailgating_alert_sent = True
    engine.active_tracks[2].tailgating_session_id = "tg-1"
    got += _alerts_for(engine, 0.6, [(1, FRONT)], 2)
    reborn = []
    t = 0.9
    while t < 6.0:
        _, alerts, _ = engine.process_frame(detected_tracks=[(1, FRONT), (3, BACK)], roi_polygon=ROI, camera_code=CAM,
                                            current_time=t, area_name="Phòng Họp")
        reborn += [a for a in alerts if a.track_id == 3 and a.event_type == "UNKNOWN_PERSON"]
        t = round(t + 0.3, 2)
    assert got == [] and reborn == []
    assert engine.active_tracks[3].tailgating_session_id == "tg-1"

def test_pair_pending_holds_the_lost_alert_up_to_the_pair_wait(monkeypatch):
    # Bộ phát hiện trà trộn đang nhớ cặp (người dẫn còn xác thực): giữ "Mất dấu" tới AI_TAILGATING_PAIR_WAIT_SECONDS,
    # kể cả khi người mất dấu không bị ai che (không có giữ chờ 3.5s)
    monkeypatch.setattr(settings, "AI_TAILGATING_PAIR_WAIT_SECONDS", 5.0)
    engine = _engine()
    for t in (0.0, 0.3):
        assert _alerts_for(engine, t, [(1, FRONT), (2, AWAY)], 2) == []
    held, late = [], []
    t = 0.6
    while t < 8.0:
        if 2 in engine.active_tracks:
            engine.active_tracks[2].tailgating_pair_pending = t < 5.0
        got = _alerts_for(engine, t, [(1, FRONT)], 2)
        (held if t < 5.0 else late).extend(got)
        t = round(t + 0.3, 2)
    assert held == []
    assert [a.event_type for a in late] == ["UNKNOWN_PERSON"] and FAST_PASS_REASON in late[0].details
