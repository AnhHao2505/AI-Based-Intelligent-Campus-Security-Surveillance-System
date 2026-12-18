from tests.test_g1_roi_pass_conclusion import STRANGER_BOX, engine, face, step


def _late_match_after_silent_c4(allowed):
    """CAM-005 18/12 11:34 #288: the stranger alert belongs to the previous track, this pass is concluded C4 without
    its own alert, then the face matches and the ENTRY check answers."""
    a = engine()
    for i in range(4):
        step(a, i * 0.1, [(7, STRANGER_BOX)])
    alerts, session = [], None
    for i in range(4, 100):
        t = round(i * 0.1, 2)
        got, events = step(a, t, [(1, STRANGER_BOX)] if t >= 3.5 else [])
        alerts += [(x.event_type, x.track_id, getattr(x, "identity_outcome", None)) for x in got]
        session = next((e["pass_id"] for e in events if e.get("pass_id")), session)
        if t == 5.0:
            a._conclude_roi_pass(a._roi_pass_by_track[1], "C4", 5.0)
            assert not a._roi_pass_by_track[1].alerted
        if t == 6.0:
            matched = face(6.0)
            matched.bbox = STRANGER_BOX
            a.associate_face(1, matched)
        if t == 6.2:
            assert session is not None
            a.queue_roi_access_result(session, face(6.2, allowed=allowed, checked=True))
    return a.active_tracks[1], alerts


def test_allowed_entry_check_after_silent_c4_makes_the_person_authorized():
    person, alerts = _late_match_after_silent_c4(allowed=True)
    assert person.security_display_state == "AUTHORIZED"
    assert person.face_info.access_checked and person.face_info.is_authorized
    assert ("IDENTITY_UPDATE", 1, "UNAUTHORIZED") not in alerts
    assert not [a for a in alerts if a[0] == "UNAUTHORIZED_PERSON"]


def test_denied_entry_check_after_silent_c4_still_reports_unauthorized():
    person, alerts = _late_match_after_silent_c4(allowed=False)
    assert person.security_display_state == "UNAUTHORIZED"
    assert ("IDENTITY_UPDATE", 1, "UNAUTHORIZED") in alerts
