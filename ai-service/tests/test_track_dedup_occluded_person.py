"""
Khử trùng lặp track không được xoá / che mất người đứng sau người khác.

Phân biệt bằng vị trí chân: một người bị detector vẽ 2 khung thì đáy và chiều cao hai khung gần trùng nhau;
hai người đứng trước sau thì chân người phía sau cao hơn rõ rệt hoặc chiều cao hai khung lệch nhau.
"""
import pytest

from src.core.entity import BoundingBox, FaceDetectionResult
from src.core.frame_analysis_engine import FrameAnalysisEngine
from src.utils.visualizer import FrameVisualizer

CAM = "CAM-001"

# Người đứng trước (gần camera: chân thấp hơn, khung cao hơn) và người đứng sau
FRONT = BoundingBox(100, 100, 220, 440)
BEHIND = BoundingBox(130, 100, 230, 360)
FAR_AWAY = BoundingBox(600, 100, 700, 360)


def _face(bbox: BoundingBox, authorized: bool = True) -> FaceDetectionResult:
    return FaceDetectionResult(
        bbox=bbox,
        score=0.92,
        matched_code="SE194249",
        matched_name="Nguyen Hoang Minh",
        is_authorized=authorized,
        access_checked=True,
    )


def _visible(engine: FrameAnalysisEngine) -> set:
    return {tid for tid, p in engine.active_tracks.items() if p.is_currently_visible}


def _code(person):
    return person.face_info.matched_code if (person.face_detected and person.face_info) else None


@pytest.mark.parametrize(
    "box_a, box_b, expected",
    [
        # Cùng chân, cùng chiều cao -> một người
        (BoundingBox(100, 100, 200, 300), BoundingBox(105, 100, 205, 300), False),
        # Lệch chân và chiều cao trong ngưỡng 15% -> một người
        (BoundingBox(100, 100, 200, 300), BoundingBox(100, 110, 200, 320), False),
        # Chân cao hơn rõ rệt (cùng chiều cao) -> hai người
        (BoundingBox(100, 100, 200, 300), BoundingBox(100, 60, 200, 260), True),
        # Cùng chân nhưng chiều cao lệch quá ngưỡng -> hai người
        (BoundingBox(100, 100, 200, 300), BoundingBox(100, 150, 200, 300), True),
    ],
)
def test_front_back_decision_uses_feet_and_height(box_a, box_b, expected):
    assert box_a.is_front_back_pair(box_b, 0.15) is expected
    assert box_b.is_front_back_pair(box_a, 0.15) is expected


def test_tolerance_is_read_from_settings(monkeypatch):
    from src.config import settings

    a = BoundingBox(100, 100, 200, 300)
    b = BoundingBox(100, 100, 200, 332)
    assert a.is_double_box_glitch(b) is False

    monkeypatch.setattr(settings, "AI_TRACK_DEDUP_FOOT_TOLERANCE", 0.25)
    assert a.is_double_box_glitch(b) is True


def test_double_box_of_same_person_still_hides_one_track():
    engine = FrameAnalysisEngine()
    box = BoundingBox(100, 100, 200, 300, confidence=0.90)
    double = BoundingBox(105, 100, 205, 300, confidence=0.70)
    assert box.iou(double) == pytest.approx(0.90, abs=0.01)

    # Frame 1: hai track ở hai chỗ khác nhau; frame 2: track 2 thành khung kép đè lên track 1
    engine.process_frame([(1, box), (2, FAR_AWAY)], camera_code=CAM, current_time=10.0)
    engine.process_frame([(1, box), (2, double)], camera_code=CAM, current_time=10.1)

    assert _visible(engine) == {1}


def test_two_people_front_and_back_with_high_iou_both_stay_visible():
    engine = FrameAnalysisEngine()
    behind = BoundingBox(100, 100, 200, 300, confidence=0.70)
    front = BoundingBox(100, 100, 200, 332, confidence=0.90)
    assert front.iou(behind) == pytest.approx(0.86, abs=0.005)
    engine.associate_face(track_id=1, face_result=_face(front))

    engine.process_frame([(1, front), (2, behind)], camera_code=CAM, current_time=10.0)
    engine.process_frame([(1, front), (2, behind)], camera_code=CAM, current_time=10.1)

    assert _visible(engine) == {1, 2}
    assert _code(engine.active_tracks[2]) is None
    # AI View cũng phải vẽ đủ hai người
    assert not FrameVisualizer._is_same_person_box(engine.active_tracks[2], engine.active_tracks[1])


@pytest.mark.parametrize("behind_already_tracked", [False, True], ids=["track_moi", "track_da_co"])
def test_person_behind_does_not_inherit_from_coasting_person_in_front(behind_already_tracked):
    """
    track_moi: người sau xuất hiện đúng lúc người trước mất dấu (đường tìm track cha).
    track_da_co: người sau đã có track, đi vào sau lưng người trước (đường NMS coasting).
    """
    engine = FrameAnalysisEngine()
    engine.associate_face(track_id=1, face_result=_face(FRONT))
    first_frame = [(1, FRONT), (2, FAR_AWAY)] if behind_already_tracked else [(1, FRONT)]
    engine.process_frame(first_frame, camera_code=CAM, current_time=10.0)
    front_person = engine.active_tracks[1]
    front_person.alert_unknown_sent = True
    front_person.alert_unauthorized_sent = True
    front_person.alert_after_hours_sent = True

    engine.process_frame([(2, BEHIND)], camera_code=CAM, current_time=10.2)

    behind_person = engine.active_tracks[2]
    assert behind_person.alert_unknown_sent is False
    assert behind_person.alert_unauthorized_sent is False
    assert behind_person.alert_after_hours_sent is False
    assert _code(behind_person) is None
    assert behind_person.is_inherited_identity is False
    assert behind_person.security_display_state != "AUTHORIZED"
    # Người trước vẫn đang coasting, không bị gộp / xoá
    assert _visible(engine) == {1, 2}


@pytest.mark.parametrize("new_id_already_tracked", [False, True], ids=["track_moi", "track_da_co"])
def test_same_person_id_switch_while_coasting_still_inherits(new_id_already_tracked):
    engine = FrameAnalysisEngine()
    old_box = BoundingBox(100, 100, 200, 300)
    new_box = BoundingBox(104, 100, 204, 302)
    engine.associate_face(track_id=1, face_result=_face(old_box, authorized=False))
    first_frame = [(1, old_box), (2, FAR_AWAY)] if new_id_already_tracked else [(1, old_box)]
    engine.process_frame(first_frame, camera_code=CAM, current_time=10.0)
    engine.active_tracks[1].alert_unknown_sent = True
    engine.active_tracks[1].alert_unauthorized_sent = True

    _, alerts, _ = engine.process_frame([(2, new_box)], camera_code=CAM, current_time=10.2)

    switched = engine.active_tracks[2]
    assert _code(switched) == "SE194249"
    assert switched.is_inherited_identity is True
    assert switched.alert_unknown_sent is True
    assert switched.alert_unauthorized_sent is True
    assert _visible(engine) == {2}
    assert alerts == []


def test_coasting_merge_still_does_not_lend_authorized_state():
    """G3.3: cùng vị trí chân nên NMS coasting vẫn gộp, nhưng không được mượn cờ xanh AUTHORIZED."""
    engine = FrameAnalysisEngine()
    old_box = BoundingBox(100, 100, 200, 300)
    new_box = BoundingBox(130, 100, 230, 300)
    engine.associate_face(track_id=1, face_result=_face(old_box))
    engine.process_frame([(1, old_box), (2, FAR_AWAY)], camera_code=CAM, current_time=10.0)
    assert engine.active_tracks[1].security_display_state == "AUTHORIZED"

    engine.process_frame([(2, new_box)], camera_code=CAM, current_time=10.1)

    assert engine.active_tracks[2].security_display_state != "AUTHORIZED"
    assert _visible(engine) == {2}
