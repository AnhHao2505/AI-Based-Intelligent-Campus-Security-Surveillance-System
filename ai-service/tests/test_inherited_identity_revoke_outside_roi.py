from src.core.entity import BoundingBox, FaceDetectionResult
from tests.test_g1_roi_pass_conclusion import INSIDE, engine, face, step

OUT_NEAR = BoundingBox(420, 150, 470, 250)
OUT_NEW = BoundingBox(425, 150, 475, 250)


def _revoked_inherited_track_outside_roi(drop):
    """18/12 CAM-005 #51: Minh (#37) có quyền đi ra khỏi ROI, ByteTrack cấp id mới ngoài ROI (kế thừa danh tính và lịch
    sử vào ROI), 2 lần quét mặt ra rõ là người khác -> pipeline gỡ danh tính kế thừa."""
    a = engine()
    a.associate_face(1, face(0.0, allowed=True, checked=True))
    step(a, 0.0, [(1, INSIDE)])
    step(a, 0.5, [(1, OUT_NEAR)])
    step(a, 0.8, [(2, OUT_NEW)])
    person = a.active_tracks[2]
    assert person.is_inherited_identity and person.has_entered_roi
    # Như VideoPipeline._clear_track_identity
    person.face_info = FaceDetectionResult(OUT_NEW, 0.9, matched_code=None)
    person.face_detected = True
    person.is_inherited_identity = False
    person.alert_unknown_sent = False
    person.unknown_verdict_time = None
    a._set_security_display_state(person, "UNKNOWN", "CAM-G1", "Danh tính kế thừa không khớp khuôn mặt")
    if drop:
        assert a.drop_inherited_roi_history(person, "CAM-G1")
    return a, person


def _alerts(a, start, end, box):
    out, t = [], start
    while t < end:
        out += [x.event_type for x in step(a, t, [(2, box)])[0]]
        t = round(t + 0.3, 2)
    return out


def test_revoked_inherited_identity_outside_roi_is_not_a_stranger_in_roi():
    a, person = _revoked_inherited_track_outside_roi(drop=True)
    assert _alerts(a, 1.0, 6.0, OUT_NEW) == []
    assert person.security_display_state == "NEUTRAL" and not person.has_entered_roi


def test_without_dropping_the_history_the_outside_person_was_alerted():
    a, _ = _revoked_inherited_track_outside_roi(drop=False)
    assert _alerts(a, 1.0, 6.0, OUT_NEW) == ["UNKNOWN_PERSON"]


def test_revoked_person_who_then_walks_into_the_roi_is_still_alerted():
    a, _ = _revoked_inherited_track_outside_roi(drop=True)
    assert _alerts(a, 1.0, 2.0, OUT_NEW) == []
    assert _alerts(a, 2.0, 7.0, INSIDE) == ["UNKNOWN_PERSON"]


def test_track_that_entered_the_roi_itself_keeps_its_history():
    a = engine()
    step(a, 0.0, [(3, INSIDE)])
    step(a, 0.5, [(3, OUT_NEAR)])
    person = a.active_tracks[3]
    assert not a.drop_inherited_roi_history(person, "CAM-G1")
    assert person.has_entered_roi
