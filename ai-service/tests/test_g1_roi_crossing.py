"""
G1 (TH8): luật cắt ngang vùng.
- Hàm hình học thuần (không OpenCV): đoạn thẳng đi xuyên polygon, cạnh vào / ra.
- Engine: cùng track_id ở 2 frame liên tiếp, chân đều ngoài ROI mà bước đi cắt ngang ROI -> coi như đã vào và rời ROI
  -> công nhận lượt và chờ mất dấu. Vào một phía ra phía khác không cần đủ dwell.
  Chạm mép rồi quay ra cùng phía -> vẫn yêu cầu ROI_MIN_DWELL_SECONDS.
"""
from src.core.entity import BoundingBox, FaceDetectionResult, Point
from src.core.frame_analysis_engine import FAST_PASS_REASON, ROI_MIN_DWELL_SECONDS, FrameAnalysisEngine
from src.utils.geometry import (
    boundary_edge_between,
    interior_point_of_crossing,
    segment_passes_through_polygon,
    segment_polygon_intersections,
)

SQUARE = [Point(200, 100), Point(400, 100), Point(400, 300), Point(200, 300)]
# Cạnh: 0 = trên (200,100)->(400,100), 1 = phải, 2 = dưới, 3 = trái
U_SHAPE = [  # chữ U mở lên trên: hai "cột" x 0..100 và 200..300, đáy y 200..300
    Point(0, 0), Point(100, 0), Point(100, 200), Point(200, 200), Point(200, 0),
    Point(300, 0), Point(300, 300), Point(0, 300),
]


# ---------------------------------------------------------------- hình học
def test_segment_through_square_both_ends_outside():
    assert segment_passes_through_polygon(Point(100, 200), Point(500, 200), SQUARE)
    assert segment_passes_through_polygon(Point(300, 0), Point(300, 400), SQUARE)
    assert segment_passes_through_polygon(Point(150, 50), Point(450, 350), SQUARE)  # chéo qua 2 góc


def test_segment_not_through_when_outside_or_touching():
    assert not segment_passes_through_polygon(Point(100, 50), Point(500, 50), SQUARE)     # hoàn toàn ngoài
    assert not segment_passes_through_polygon(Point(100, 100), Point(500, 100), SQUARE)   # chạy dọc cạnh trên
    assert not segment_passes_through_polygon(Point(100, 200), Point(300, 0), SQUARE)     # chỉ chạm góc trên-trái


def test_segment_with_endpoint_inside_is_not_a_crossing():
    assert not segment_passes_through_polygon(Point(100, 200), Point(300, 200), SQUARE)
    assert not segment_passes_through_polygon(Point(300, 200), Point(500, 200), SQUARE)


def test_concave_polygon_notch():
    # Đi ngang qua khe của chữ U (y = 100, x 120..180): ngoài polygon hoàn toàn
    assert not segment_passes_through_polygon(Point(120, 100), Point(180, 100), U_SHAPE)
    # Đi ngang qua cả hai cột (y = 100, từ x = -50 tới 350): xuyên qua phần trong
    assert segment_passes_through_polygon(Point(-50, 100), Point(350, 100), U_SHAPE)
    # Đi ngang qua đáy (y = 250)
    assert segment_passes_through_polygon(Point(-50, 250), Point(350, 250), U_SHAPE)


def test_intersections_sorted_and_edges():
    hits = segment_polygon_intersections(Point(100, 200), Point(500, 200), SQUARE)
    assert [e for _, e in hits] == [3, 1]
    assert hits[0][0] < hits[1][0]
    mid = interior_point_of_crossing(Point(100, 200), Point(500, 200), SQUARE)
    assert mid is not None and 200 < mid.x < 400 and mid.y == 200


def test_boundary_edge_between():
    inside = Point(300, 200)
    assert boundary_edge_between(inside, Point(100, 200), SQUARE) == 3
    assert boundary_edge_between(inside, Point(500, 200), SQUARE) == 1
    assert boundary_edge_between(inside, Point(300, 0), SQUARE) == 0
    assert boundary_edge_between(inside, Point(300, 400), SQUARE) == 2
    assert boundary_edge_between(inside, Point(310, 210), SQUARE) is None


# ---------------------------------------------------------------- engine
CAM = "CAM-G1-X"
LEFT = BoundingBox(50, 150, 100, 250)       # chân (75, 250)
NEAR_LEFT = BoundingBox(185, 150, 235, 250)  # chân (210, 250): trong ROI, sát mép trái
INSIDE = BoundingBox(270, 150, 330, 250)    # chân (300, 250)
RIGHT = BoundingBox(450, 150, 500, 250)     # chân (475, 250)
ABOVE_LEFT = BoundingBox(50, 0, 100, 60)    # chân (75, 60): ngoài ROI, không cắt ngang khi đi sang phải
ABOVE_RIGHT = BoundingBox(450, 0, 500, 60)


def _engine(**kw):
    return FrameAnalysisEngine(access_grace_period=1.5, unknown_alert_cooldown=30.0,
                               unauthorized_alert_cooldown=30.0, camera_unknown_min_interval=3.0, **kw)


def _step(engine, t, tracks, **kw):
    _, alerts, _ = engine.process_frame(
        detected_tracks=tracks, roi_polygon=SQUARE, camera_code=CAM, current_time=t, area_name="Kho", **kw
    )
    return alerts


def test_crossing_between_two_frames_alerts_fast_pass():
    engine = _engine()
    assert _step(engine, 0.0, [(1, LEFT)]) == []
    assert _step(engine, 0.1, [(1, RIGHT)]) == []
    alerts = _step(engine, 1.7, [])
    assert [a.event_type for a in alerts] == ["UNKNOWN_PERSON"]
    assert f"Lý do: {FAST_PASS_REASON}" in alerts[0].details
    p = engine.active_tracks[1]
    assert p.has_entered_roi and p.security_display_state == "UNKNOWN"


def test_walking_past_without_crossing_does_not_alert():
    engine = _engine()
    _step(engine, 0.0, [(1, ABOVE_LEFT)])
    assert _step(engine, 0.1, [(1, ABOVE_RIGHT)]) == []
    assert not engine.active_tracks[1].has_entered_roi


def test_crossing_requires_consecutive_frames_of_same_track():
    engine = _engine()
    _step(engine, 0.0, [(1, LEFT)])
    _step(engine, 0.1, [])                      # track 1 không có ở frame này
    assert _step(engine, 0.2, [(1, RIGHT)]) == []
    # Khác track_id ở hai frame -> không có vị trí frame trước
    engine2 = _engine()
    _step(engine2, 0.0, [(1, LEFT)])
    assert _step(engine2, 0.1, [(2, RIGHT)]) == []


def test_pass_through_short_dwell_alerts_without_min_dwell():
    engine = _engine()
    _step(engine, 0.0, [(1, LEFT)])
    _step(engine, 0.10, [(1, INSIDE)])
    assert _step(engine, 0.15, [(1, RIGHT)]) == []  # ở trong ROI 0.05s < ROI_MIN_DWELL_SECONDS
    alerts = _step(engine, 1.8, [])
    assert 0.05 < ROI_MIN_DWELL_SECONDS
    assert [a.event_type for a in alerts] == ["UNKNOWN_PERSON"]


def test_touch_edge_and_back_same_side_keeps_min_dwell():
    engine = _engine()
    _step(engine, 0.0, [(1, LEFT)])
    _step(engine, 0.10, [(1, NEAR_LEFT)])
    assert _step(engine, 0.15, [(1, LEFT)]) == []   # cùng phía, < dwell -> chống rung, không cảnh báo


def test_touch_edge_and_back_same_side_after_min_dwell_alerts():
    engine = _engine()
    _step(engine, 0.0, [(1, LEFT)])
    _step(engine, 0.10, [(1, NEAR_LEFT)])
    assert _step(engine, 0.10 + ROI_MIN_DWELL_SECONDS + 0.05, [(1, LEFT)]) == []
    alerts = _step(engine, 2.0, [])
    assert [a.event_type for a in alerts] == ["UNKNOWN_PERSON"]


def test_crossing_identified_person_is_not_fast_pass():
    engine = _engine()
    _step(engine, 0.0, [(1, LEFT)])
    engine.associate_face(1, FaceDetectionResult(
        bbox=BoundingBox(60, 155, 80, 175), score=0.7, matched_code="SV-001", matched_name="A",
        is_authorized=True, access_checked=True, matched_at=0.0, seen_at=0.0))
    assert _step(engine, 0.1, [(1, RIGHT)]) == []


def test_crossing_public_area_daytime_no_alert():
    """V186: khu công cộng không còn tự miễn; camera công cộng tắt cảnh báo người lạ ban ngày thì không báo."""
    from src.core.alert_gate import AlertGate
    engine = _engine()
    engine.alert_gate = AlertGate(unknown=False, unauthorized=False)
    _step(engine, 0.0, [(1, LEFT)], is_public_area=True)
    assert _step(engine, 0.1, [(1, RIGHT)], is_public_area=True) == []
    assert _step(engine, 2.0, [], is_public_area=True) == []
