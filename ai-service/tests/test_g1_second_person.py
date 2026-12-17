"""
G1 (TH9): không mất cảnh báo người thứ hai.
- Cảnh báo mất dấu dùng cooldown theo track và vùng, bỏ qua camera_unknown_min_interval.
- Anchor cảnh báo người lạ theo vị trí: track từng hiển thị CÙNG LÚC với track của anchor là người khác -> không ghép.
  Anchor của người đã rời ROI: chỉ ghép khi track mới xuất hiện trong TRACK_COASTING_SECONDS kể từ lúc track cũ mất
  dấu (đổi ID); muộn hơn là người khác -> cảnh báo riêng. Người đứng / biến mất trong ROI: giữ cách ghép cũ.
- details KHÔNG có dòng đếm "Cùng lúc có N người trong vùng" (đã bỏ).
"""
from src.core.entity import BoundingBox, Point
from src.core.frame_analysis_engine import FAST_PASS_REASON, FrameAnalysisEngine, TRACK_COASTING_SECONDS

CAM = "CAM-G1-2P"
ROI = [Point(200, 50), Point(400, 50), Point(400, 300), Point(200, 300)]
# Người A: dải dưới (chân y = 250); người B: dải trên (chân y = 160)
A_LEFT, A_IN, A_RIGHT = BoundingBox(50, 150, 100, 250), BoundingBox(270, 150, 330, 250), BoundingBox(450, 150, 500, 250)
B_LEFT, B_IN, B_RIGHT = BoundingBox(50, 60, 100, 160), BoundingBox(270, 60, 330, 160), BoundingBox(450, 60, 500, 160)


def _engine():
    return FrameAnalysisEngine(
        max_inactive_seconds=4.0, access_grace_period=1.5, unknown_alert_cooldown=30.0,
        unauthorized_alert_cooldown=30.0, camera_unknown_min_interval=3.0,
    )


def _step(engine, t, tracks):
    _, alerts, _ = engine.process_frame(detected_tracks=tracks, roi_polygon=ROI, camera_code=CAM,
                                        current_time=t, area_name="Phòng Server")
    return [a for a in alerts if a.event_type in ("UNKNOWN_PERSON", "PERSON_INTRUSION")]


def test_two_people_less_than_3s_apart_get_two_alerts():
    engine = _engine()
    alerts = []
    alerts += _step(engine, 0.0, [(1, A_LEFT)])
    alerts += _step(engine, 0.1, [(1, A_IN)])
    # B đi đúng đường của A (cùng chỗ ra) -> nếu không có tập "cùng lúc" thì B bị ghép nhầm vào anchor của A
    alerts += _step(engine, 0.4, [(1, A_RIGHT), (2, A_LEFT)])    # A ra (cảnh báo), B xuất hiện cùng lúc
    alerts += _step(engine, 0.5, [(1, A_RIGHT), (2, A_LEFT)])
    for t in (1.0, 1.5, 2.0):                                    # A khuất hẳn khỏi khung
        alerts += _step(engine, t, [(2, A_LEFT)])
    alerts += _step(engine, 2.1, [(2, A_IN)])
    alerts += _step(engine, 2.4, [(2, A_RIGHT)])
    alerts += _step(engine, 4.0, [])                 # B ra cách A 2.0s (< camera_unknown_min_interval 3s)
    assert [(a.event_type, a.track_id) for a in alerts] == [("UNKNOWN_PERSON", 1), ("UNKNOWN_PERSON", 2)]
    assert alerts[0].roi_session_id != alerts[1].roi_session_id
    assert all(f"Lý do: {FAST_PASS_REASON}" in a.details for a in alerts)


def test_two_people_side_by_side_exit_together_both_alerted_without_count_line():
    engine = _engine()
    _step(engine, 0.0, [(1, A_LEFT), (2, B_LEFT)])
    _step(engine, 0.1, [(1, A_IN), (2, B_IN)])
    alerts = _step(engine, 0.4, [(1, A_RIGHT), (2, B_IN)])       # A ra trước, B còn trong ROI
    assert alerts == []
    assert _step(engine, 0.6, [(2, B_RIGHT)]) == []
    alerts = _step(engine, 2.2, [])
    assert {a.track_id for a in alerts} == {1, 2}
    assert len({a.roi_session_id for a in alerts}) == 2
    assert all("Cùng lúc" not in a.details for a in alerts)


def test_single_person_has_no_count_line():
    engine = _engine()
    _step(engine, 0.0, [(1, A_LEFT)])
    _step(engine, 0.1, [(1, A_IN)])
    assert _step(engine, 0.4, [(1, A_RIGHT)]) == []
    alerts = _step(engine, 2.0, [])
    assert len(alerts) == 1 and "Cùng lúc" not in alerts[0].details


def test_other_person_10s_later_at_same_spot_gets_own_alert():
    # A chạy qua, 10 s sau B chạy qua đúng chỗ đó (không cùng lúc, muộn hơn TRACK_COASTING_SECONDS) -> 2 cảnh báo
    engine = _engine()
    _step(engine, 0.0, [(1, A_LEFT)])
    _step(engine, 0.1, [(1, A_IN)])
    assert _step(engine, 0.4, [(1, A_RIGHT)]) == []
    first = _step(engine, 2.0, [])
    assert len(first) == 1
    _step(engine, 4.6, [])                       # A bị xoá khỏi active_tracks (quá max_inactive_seconds)
    assert 1 not in engine.active_tracks
    alerts = []
    alerts += _step(engine, 10.4, [(7, A_LEFT)])
    alerts += _step(engine, 10.5, [(7, A_IN)])
    alerts += _step(engine, 10.8, [(7, A_RIGHT)])
    alerts += _step(engine, 12.4, [])
    assert [(a.event_type, a.track_id) for a in alerts] == [("UNKNOWN_PERSON", 7)]
    assert alerts[0].roi_session_id != first[0].roi_session_id


def test_id_switch_within_half_second_stays_one_alert():
    # Một người đứng trong ROI bị chốt UNKNOWN, ByteTrack đổi ID (mất dấu 0.5 s ở cùng chỗ) -> vẫn 1 cảnh báo
    engine = _engine()
    alerts = []
    for t in (0.0, 0.5, 1.0, 1.6, 2.0):
        alerts += _step(engine, t, [(1, A_IN)])
    assert [a.track_id for a in alerts] == [1]
    for t in (2.5, 3.0, 4.0, 5.0, 6.0):
        alerts += _step(engine, t, [(2, A_IN)])
    assert [a.track_id for a in alerts] == [1]


def test_anchor_merge_window_is_track_coasting_seconds():
    engine = _engine()
    _step(engine, 0.0, [(1, A_LEFT)])
    _step(engine, 0.1, [(1, A_IN)])
    _step(engine, 0.4, [(1, A_RIGHT)])         # track 1 thấy lần cuối ở 0.4
    _step(engine, 2.0, [])
    engine.active_tracks.pop(1)
    find = engine._find_active_zone_unknown_anchor
    assert find(CAM, "Vùng ROI", A_RIGHT, 2.0, track_id=9, track_first_seen=0.4 + 0.5) is not None
    assert find(CAM, "Vùng ROI", A_RIGHT, 2.0, track_id=9, track_first_seen=0.4 + TRACK_COASTING_SECONDS) is not None
    assert find(CAM, "Vùng ROI", A_RIGHT, 12.0, track_id=9, track_first_seen=0.4 + 10.0) is None


def test_anchor_skips_track_seen_together_with_anchor_track():
    engine = _engine()
    _step(engine, 0.0, [(1, A_LEFT), (2, B_LEFT)])
    _step(engine, 0.1, [(1, A_IN), (2, B_LEFT)])
    _step(engine, 0.4, [(1, A_RIGHT), (2, B_LEFT)])
    _step(engine, 2.0, [(2, B_LEFT)])
    anchors = engine._zone_unknown_alert_anchors[(CAM, "Vùng ROI")]
    assert 2 in anchors[-1]["co_visible"]
    engine.active_tracks[1].is_currently_visible = False
    assert engine._find_active_zone_unknown_anchor(CAM, "Vùng ROI", A_RIGHT, 1.0, track_id=2) is None
    assert engine._find_active_zone_unknown_anchor(CAM, "Vùng ROI", A_RIGHT, 1.0, track_id=99) is not None


def test_stranger_alerted_inside_roi_then_reentering_after_leaving_gets_new_alert():
    """
    CAM-005 16/12 #678 -> #683: người lạ vào ROI, bị cảnh báo khi còn TRONG ROI (anchor ghi lúc đó), đi ra rồi mất
    dấu. ~7 s sau (track id mới, quá cửa sổ kế thừa 4 s) lại vào đúng chỗ đó -> phải có cảnh báo mới. Trước đây anchor
    ghi ở nhánh cảnh báo trong ROI luôn left_roi=False nên bị ghép như người đứng yên bị mất dấu, nuốt cảnh báo 30 s.
    """
    engine = _engine()
    alerts = []
    alerts += _step(engine, 0.0, [(1, A_LEFT)])
    for t in (0.1, 0.6, 1.1, 1.7):                       # đứng trong ROI tới khi hết thời gian chờ xác thực
        alerts += _step(engine, t, [(1, A_IN)])
    assert [a.track_id for a in alerts] == [1]
    alerts += _step(engine, 1.9, [(1, A_RIGHT)])         # ra khỏi ROI
    for t in (2.5, 4.0, 6.0, 8.0):                       # khuất hẳn
        alerts += _step(engine, t, [])
    assert [a.track_id for a in alerts] == [1]

    alerts += _step(engine, 9.0, [(2, A_LEFT)])           # vào lại, track mới
    for t in (9.1, 9.6, 10.1, 10.7, 11.2):
        alerts += _step(engine, t, [(2, A_IN)])
    assert [a.track_id for a in alerts] == [1, 2]


def test_anchor_follows_merged_track_so_reentry_after_leaving_gets_new_alert():
    """
    CAM-005 16/12 19:36: #153 -> #155 (đổi id, #155 bị cảnh báo trong ROI, anchor ghi tên #155) -> ByteTrack trả lại
    #153 (gộp, #155 bị xoá) -> #153 đi ra khỏi ROI rồi khuất -> 8 s sau #205 vào đúng chỗ đó phải có cảnh báo mới.
    Trước đây anchor vẫn mang tên #155 đã xoá: không được cập nhật lúc người ra ROI nên nuốt cảnh báo của #205.
    """
    engine = _engine()
    alerts = []
    alerts += _step(engine, 0.0, [(153, A_LEFT)])
    alerts += _step(engine, 0.1, [(153, A_IN)])
    alerts += _step(engine, 0.2, [(155, A_IN)])            # đổi id ngay trong ROI
    for t in (0.6, 1.1, 1.7):
        alerts += _step(engine, t, [(155, A_IN)])
    assert [a.track_id for a in alerts] == [155]
    alerts += _step(engine, 1.8, [(153, A_IN)])            # id cũ quay lại, #155 bị gộp
    assert 155 not in engine.active_tracks
    alerts += _step(engine, 2.0, [(153, A_RIGHT)])         # ra khỏi ROI
    for t in (2.5, 4.0, 7.0):
        alerts += _step(engine, t, [])
    assert [a.track_id for a in alerts] == [155]

    alerts += _step(engine, 10.0, [(205, A_LEFT)])         # người vào lại, track mới
    for t in (10.1, 10.6, 11.1, 11.7, 12.2):
        alerts += _step(engine, t, [(205, A_IN)])
    assert [a.track_id for a in alerts] == [155, 205]
