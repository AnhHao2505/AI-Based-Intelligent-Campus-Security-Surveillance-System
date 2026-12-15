from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from types import SimpleNamespace
from unittest.mock import Mock

import numpy as np
import pytest

from src.config import settings
from src.core.alert_gate import AlertGate
from src.core.entity import BoundingBox, FaceDetectionResult, Point
from src.core.frame_analysis_engine import FAST_PASS_REASON, TRACK_COASTING_SECONDS, FrameAnalysisEngine
from src.pipeline.video_pipeline import VideoPipeline


ROI = [Point(200, 100), Point(400, 100), Point(400, 300), Point(200, 300)]
LEFT = BoundingBox(50, 150, 100, 250)
INSIDE = BoundingBox(270, 150, 330, 250)
RIGHT = BoundingBox(450, 150, 500, 250)
NEAR_LEFT = BoundingBox(181, 150, 221, 250)
OUTSIDE_LEFT = BoundingBox(177, 150, 217, 250)


def engine(**kwargs):
    return FrameAnalysisEngine(after_hour_start="22:00", after_hour_end="06:00",
                               access_grace_period=1.5, camera_unknown_min_interval=3.0, **kwargs)


def step(analysis, now, tracks=(), **kwargs):
    _, alerts, events = analysis.process_frame(list(tracks), ROI, "CAM-G1", now, area_name="Kho", **kwargs)
    return alerts, events


def face(t, code="EMP-A", allowed=False, checked=False):
    return FaceDetectionResult(INSIDE, 0.95, matched_code=code, matched_name=code,
                               matched_at=t, seen_at=t, access_checked=checked,
                               is_authorized=allowed, access_reason="Cấp độ không đủ" if not allowed else None)


def crossing(analysis, tid=1, identity=None, start=0.0, **kwargs):
    step(analysis, start, [(tid, LEFT)])
    if identity is not None:
        analysis.associate_face(tid, identity)
    return step(analysis, start + 0.1, [(tid, RIGHT)], **kwargs)


def test_n1_crossing_after_a_real_roi_frame_alerts_only_on_loss():
    a = engine()
    step(a, 0.0, [(1, LEFT)])
    step(a, 0.1, [(1, INSIDE)])
    assert step(a, 1.0, [(1, RIGHT)])[0] == []
    assert step(a, 1.0 + TRACK_COASTING_SECONDS)[0] == []
    alerts, _ = step(a, 2.6)
    assert [item.event_type for item in alerts] == ["UNKNOWN_PERSON"]
    assert FAST_PASS_REASON in alerts[0].details
    assert len(a.active_fast_pass_markers(2.6)) == 1
    assert step(a, 3.4)[0] == []


def test_n2_crossing_preserves_the_real_frame_and_the_interpolated_point():
    a = engine()
    frame = np.full((8, 8, 3), 15, dtype=np.uint8)
    assert crossing(a, evidence_frame=frame, captured_at="2026-12-13T00:00:00.100Z")[0] == []
    alarm, = step(a, 1.8)[0]
    roi_pass = a.roi_passes[alarm.roi_session_id]
    assert roi_pass.entry_kind == "CROSSING" and roi_pass.interpolated
    assert 200 < roi_pass.crossing_point.x < 400
    assert roi_pass.evidence_bbox == RIGHT
    assert np.array_equal(alarm.evidence_frame, frame)
    assert alarm.frame_captured_at.endswith(".100Z")
    assert "evidence_frame" not in alarm.to_dict()


def test_n3_visible_person_gets_a_normal_verdict():
    a = engine()
    step(a, 0.0, [(1, BoundingBox(265, 210, 325, 250))])
    step(a, 0.1, [(1, INSIDE)])
    alarm, = step(a, 1.6, [(1, INSIDE)])[0]
    assert alarm.event_type == "UNKNOWN_PERSON"
    assert FAST_PASS_REASON not in alarm.details and not a.fast_pass_markers


def test_n4_oscillating_at_the_edge_never_gets_the_lost_marker():
    a = engine()
    alarms = []
    for n in range(51):
        alarms.extend(step(a, n / 10, [(1, OUTSIDE_LEFT if n % 2 == 0 else NEAR_LEFT)])[0])
    assert all(FAST_PASS_REASON not in alert.details for alert in alarms)
    assert not a.fast_pass_markers


def test_n5_briefly_inside_then_standing_outside_concludes_normally():
    a = engine()
    step(a, 0.0, [(1, INSIDE)])
    assert step(a, 0.05, [(1, RIGHT)])[0] == []
    alarm, = step(a, 1.6, [(1, RIGHT)])[0]
    assert FAST_PASS_REASON not in alarm.details
    assert a.roi_passes[alarm.roi_session_id].conclusion == "C4"


@pytest.mark.parametrize("delete_track", [False, True], ids=["N6-occluded", "N7-expired"])
def test_deny_after_loss_is_routed_to_the_original_pass(delete_track):
    a = engine(max_inactive_seconds=0.4 if delete_track else 4.0)
    _, entries = crossing(a, identity=face(0.02))
    request, = entries
    assert step(a, 0.6)[0] == []
    assert (1 not in a.active_tracks) == delete_track
    matcher = Mock()
    matcher.check_camera_access.return_value = (False, "Cấp độ không đủ", "Kho", "NONE", None)
    pipeline = SimpleNamespace(camera_code="CAM-G1", face_matcher=matcher, analysis_engine=a)
    pipeline._apply_access_decision = VideoPipeline._apply_access_decision.__get__(pipeline)
    pipeline._apply_roi_access_result = VideoPipeline._apply_roi_access_result.__get__(pipeline)
    VideoPipeline._check_roi_pass_access(pipeline, request["pass_id"], request["access_face"], request["roi_label"])
    alert, = step(a, 0.7)[0]
    assert alert.event_type == "UNAUTHORIZED_PERSON"
    assert "EMP-A" in alert.details
    assert alert.roi_session_id == request["pass_id"]
    assert matcher.check_camera_access.call_args.kwargs["event_direction"] == "ENTRY"
    assert step(a, 1.0)[0] == []


def test_n8_timeout_without_cache_keeps_identity_and_late_allow_updates_the_same_alert(monkeypatch):
    monkeypatch.setattr(settings, "ACCESS_CHECK_TIMEOUT_SECONDS", 0.5)
    a = engine()
    _, entries = crossing(a, identity=face(0.02))
    session = entries[0]["pass_id"]
    alarm, = step(a, 0.9)[0]
    assert alarm.roi_session_id == session and alarm.verification_status == "UNVERIFIED_TIMEOUT"
    assert "EMP-A" in alarm.details and not a.fast_pass_markers
    a.queue_roi_access_result(session, face(1.1, allowed=True, checked=True))
    update, = step(a, 1.2)[0]
    assert update.roi_session_id == session and update.identity_outcome == "AUTHORIZED"
    assert step(a, 2.0)[0] == []


@pytest.mark.parametrize("cooldown", [None, 0.0], ids=["default-cooldown", "zero-cooldown"])
@pytest.mark.parametrize("complete_first", [True, False], ids=["deny-first", "timeout-first"])
def test_n9_access_and_timeout_conclude_once(monkeypatch, complete_first, cooldown):
    monkeypatch.setattr(settings, "ACCESS_CHECK_TIMEOUT_SECONDS", 0.5)
    a = engine(unauthorized_alert_cooldown=cooldown)
    _, entries = crossing(a, identity=face(0.02))
    session = entries[0]["pass_id"]
    alarms = [] if complete_first else step(a, 0.9)[0]
    deny_at = 0.7 if complete_first else 0.91
    with ThreadPoolExecutor(max_workers=2) as pool:
        jobs = [pool.submit(a.queue_roi_access_result, session, face(deny_at, checked=True)) for _ in range(2)]
        for job in jobs:
            job.result()
    alarms += step(a, deny_at)[0]
    if complete_first:
        # Observe the same track after DENY but before timeout, so last_seen_at cannot mask a duplicate.
        alarms += step(a, 0.75, [(1, RIGHT)])[0]
    alarms += step(a, 1.0)[0]
    assert [alarm.event_type for alarm in alarms] == ["UNAUTHORIZED_PERSON"]
    assert alarms[0].roi_session_id == session
    assert alarms[0].verification_status == (None if complete_first else "UNVERIFIED_TIMEOUT")


def test_n10_callback_cannot_mutate_a_new_person_with_the_same_track_id():
    a = engine(max_inactive_seconds=0.4)
    _, entries = crossing(a, identity=face(0.02))
    session = entries[0]["pass_id"]
    step(a, 0.6)
    assert 1 not in a.active_tracks
    a.associate_face(1, face(0.7, code="EMP-B", allowed=True, checked=True))
    step(a, 0.7, [(1, INSIDE)])
    a.queue_roi_access_result(session, face(0.8, checked=True))
    alarm, = step(a, 0.9, [(1, INSIDE)])[0]
    assert "EMP-A" in alarm.details and alarm.roi_session_id == session
    assert a.active_tracks[1].face_info.matched_code == "EMP-B"
    assert a.active_tracks[1].security_display_state == "AUTHORIZED"


@pytest.mark.parametrize(
    "pending, expected_status", [(False, None), (True, "UNVERIFIED_TIMEOUT")], ids=["S3-denied", "S4-timeout"],
)
def test_inherited_identity_does_not_add_stranger_alert_to_access_verdict(pending, expected_status):
    a = engine()
    a.associate_face(1, face(0.0, allowed=pending, checked=not pending))
    first_alerts, first_entries = step(a, 0.0, [(1, INSIDE)])
    entry, = first_entries
    assert bool(first_alerts) is not pending

    alerts = list(first_alerts)
    for tenth in range(3, 101):
        detected = [(2, INSIDE)] if tenth < 50 else []
        frame_alerts, _ = step(a, tenth / 10, detected)
        alerts.extend(frame_alerts)

    assert [(alert.event_type, alert.verification_status, alert.track_id) for alert in alerts] == [
        ("UNAUTHORIZED_PERSON", expected_status, 1),
    ]
    assert alerts[0].roi_session_id == entry["pass_id"]
    assert not a.fast_pass_markers


@pytest.mark.parametrize("reverify_at", [0.5, 2.0], ids=["N11", "N12"])
def test_parent_merge_preserves_inherited_authorized_state(reverify_at):
    a = engine()
    a.associate_face(1, face(0.0, allowed=True, checked=True))
    step(a, 0.0, [(1, INSIDE)])
    assert a.active_tracks[1].security_display_state == "AUTHORIZED"

    alerts, events = step(a, 0.3, [(2, INSIDE)])
    assert alerts == [] and events == []
    assert 1 not in a.active_tracks
    person = a.active_tracks[2]
    assert person.security_display_state == "AUTHORIZED"
    assert person.is_inherited_identity and person.face_info.is_inherited
    assert person.identity_verified_at is None

    if reverify_at > a.access_grace_period:
        assert step(a, 1.9, [(2, INSIDE)])[0] == []
        assert person.security_display_state == "AUTHORIZED" and person.is_inherited_identity

    # An independent face match clears the inheritance flag in the live scanner.
    person.is_inherited_identity = False
    a.associate_face(2, face(reverify_at, allowed=True, checked=True))
    assert step(a, reverify_at, [(2, INSIDE)])[0] == []
    assert person.security_display_state == "AUTHORIZED"
    assert not person.is_inherited_identity and not person.face_info.is_inherited
    assert person.identity_verified_at == reverify_at


@pytest.mark.parametrize(
    "leave_at, reverify_at", [(5.0, None), (1.0, None), (5.0, 1.0), (2.5, 3.0)],
    ids=["S1-stays", "S2-leaves-quickly", "S5-reverified", "S6-leaves-before-reverification"],
)
def test_authorized_parent_merge_ends_silently_on_loss(leave_at, reverify_at):
    a = engine()
    a.associate_face(1, face(0.0, allowed=True, checked=True))
    assert step(a, 0.0, [(1, INSIDE)])[0] == []
    assert step(a, 0.3, [(2, INSIDE)]) == ([], [])
    person = a.active_tracks[2]
    assert person.security_display_state == "AUTHORIZED" and person.is_inherited_identity

    reverified = reverify_at is not None and reverify_at < leave_at
    if reverified:
        person.is_inherited_identity = False  # The live scanner cleared inheritance after re-matching.
        a.associate_face(2, face(reverify_at, allowed=True, checked=True))
        assert step(a, reverify_at, [(2, INSIDE)])[0] == []
    assert step(a, leave_at - 0.1, [(2, INSIDE)]) == ([], [])

    roi_pass = a._roi_pass_by_track[2]
    assert step(a, leave_at) == ([], [])
    assert step(a, leave_at + TRACK_COASTING_SECONDS) == ([], [])
    assert roi_pass.conclusion == ("C1" if reverified else "C1 (kế thừa)")
    assert not roi_pass.alerted
    assert not a.fast_pass_markers


@pytest.mark.parametrize(
    "parent_state, checked, allowed",
    [("VERIFYING", True, True), ("AUTHORIZED", False, True), ("AUTHORIZED", True, False)],
    ids=["parent-not-authorized", "parent-not-checked", "parent-denied"],
)
def test_parent_without_verified_allow_does_not_exempt_inherited_track(parent_state, checked, allowed):
    a = engine()
    a.associate_face(1, face(0.0, allowed=True, checked=True))
    assert step(a, 0.0, [(1, INSIDE)])[0] == []
    parent = a.active_tracks[1]
    parent.security_display_state = parent_state
    parent.face_info.access_checked = checked
    parent.face_info.is_authorized = allowed
    assert step(a, 0.3, [(2, INSIDE)])[0] == []
    assert a.active_tracks[2].is_inherited_identity

    alert, = step(a, 1.9)[0]
    assert alert.event_type == "UNKNOWN_PERSON"
    assert FAST_PASS_REASON in alert.details
    assert a.roi_passes[alert.roi_session_id].conclusion == "C5"


def test_new_unmatched_track_still_emits_c5_with_authorized_person_present():
    a = engine()
    other = BoundingBox(350, 150, 390, 250)
    a.associate_face(1, face(0.0, allowed=True, checked=True))
    assert step(a, 0.0, [(1, INSIDE)])[0] == []
    assert step(a, 0.3, [(1, INSIDE), (2, other)])[0] == []
    assert not a.active_tracks[2].is_inherited_identity

    alert, = step(a, 1.9, [(1, INSIDE)])[0]
    assert alert.track_id == 2 and FAST_PASS_REASON in alert.details
    assert a.roi_passes[alert.roi_session_id].conclusion == "C5"


def test_n13_other_visible_person_does_not_hide_the_incident_but_hides_the_marker():
    a = engine()
    step(a, 0.0, [(1, INSIDE), (2, LEFT)])
    step(a, 0.4, [(1, INSIDE), (2, LEFT)])
    alarms, _ = step(a, 2.0, [(2, INSIDE)])
    [alarm] = [item for item in alarms if FAST_PASS_REASON in item.details]
    assert alarm.track_id == 1
    assert alarm.roi_session_id in a.fast_pass_markers
    assert a.active_fast_pass_markers(2.0) == []


def test_n14_two_sequential_crossings_keep_separate_sessions_and_true_seen_time():
    a = engine()
    crossing(a)
    first, = step(a, 1.7)[0]
    crossing(a, tid=2, start=2.0)
    second, = step(a, 3.8)[0]
    assert first.roi_session_id != second.roi_session_id
    anchors = a._zone_unknown_alert_anchors[("CAM-G1", "Vùng ROI")]
    assert [anchor["last_seen"] for anchor in anchors] == [0.1, 2.1]


def test_n15_skipping_inference_does_not_establish_loss():
    a = engine()
    crossing(a)
    assert a.advance_roi_access("CAM-G1", "Kho", 3.0, None) == []
    assert a.advance_roi_access("CAM-G1", "Kho", 3.5, None) == []
    alarm, = step(a, 3.6)[0]
    assert FAST_PASS_REASON in alarm.details


def test_n16_born_inside_and_immediately_lost_qualifies():
    a = engine()
    step(a, 0.0, [(1, INSIDE)])
    alarm, = step(a, 1.7)[0]
    assert FAST_PASS_REASON in alarm.details
    assert a.roi_passes[alarm.roi_session_id].entry_kind == "OBSERVED_INSIDE"


@pytest.mark.parametrize("condition", ["C2", "C3", "C4", "C5"])
def test_k7_disabled_alert_concludes_without_emitting(condition):
    a = engine()
    a.alert_gate = AlertGate(unknown=False, unauthorized=False, intrusion=False)
    if condition in ("C2", "C3"):
        _, entries = crossing(a, identity=face(0.0))
        if condition == "C2":
            a.queue_roi_access_result(entries[0]["pass_id"], face(0.5, checked=True))
        assert step(a, 3.0)[0] == []
    else:
        crossing(a)
        assert step(a, 3.0, [(1, RIGHT)] if condition == "C4" else [])[0] == []
    assert Counter(p.conclusion for p in a.roi_passes.values()) == {f"{condition} (cổng tắt)": 1}
    assert not a.fast_pass_markers


def test_short_same_edge_touch_never_qualifies():
    a = engine()
    step(a, 0.0, [(1, OUTSIDE_LEFT)])
    step(a, 0.1, [(1, NEAR_LEFT)])
    step(a, 0.15, [(1, OUTSIDE_LEFT)])
    assert step(a, 1.8, [(1, OUTSIDE_LEFT)])[0] == []
    assert step(a, 3.5)[0] == []


def test_motion_gate_requests_yolo_when_coasting_expires():
    from src.core.entity import MotionResult
    from src.core.zone_state_machine import ZoneState

    a = engine()
    crossing(a)
    frame = np.zeros((8, 8, 3), dtype=np.uint8)
    pipeline = SimpleNamespace(
        analysis_engine=a, enable_motion_gating=True,
        state_machine=SimpleNamespace(state=ZoneState.IDLE),
        _last_heartbeat_time=0.1, heartbeat_interval_seconds=4.0,
        _last_idle_log_time=0.0, _flush_suspicious_pending=Mock(),
        _gate_alerts=lambda alerts, now: alerts,
    )
    assert VideoPipeline._motion_gate(pipeline, frame, 0.9, False, MotionResult(), False, []) is not None
    assert VideoPipeline._motion_gate(pipeline, frame, 1.8, False, MotionResult(), False, []) is None


@pytest.mark.parametrize("enabled", [False, True])
def test_motion_gated_access_result_reaches_pipeline_alert_gate(enabled):
    a = engine()
    _, entries = crossing(a, identity=face(0.02))
    a.queue_roi_access_result(entries[0]["pass_id"], face(0.2, checked=True))
    frame = np.zeros((8, 8, 3), dtype=np.uint8)
    pipeline = SimpleNamespace(
        camera_code="CAM-G1", analysis_engine=a, face_matcher=None,
        alert_gate=AlertGate(unauthorized=enabled),
        _apply_pending_detector_swap=Mock(), _apply_schedule=Mock(return_value=None),
        _run_motion_detection=Mock(return_value=(None, False, False)),
        _motion_gate=Mock(return_value=(frame, [], [])), _dispatch_alerts=Mock(),
        _update_incident_recording=Mock(),
    )
    pipeline._gate_alerts = Mock(wraps=VideoPipeline._gate_alerts.__get__(pipeline))
    _, _, alerts = VideoPipeline.process_frame(pipeline, frame, current_time=0.25)
    assert pipeline._gate_alerts.call_args.args[0][0].event_type == "UNAUTHORIZED_PERSON"
    assert [alert.event_type for alert in alerts] == (["UNAUTHORIZED_PERSON"] if enabled else [])
    assert pipeline._dispatch_alerts.called is enabled


def test_timeout_reuses_existing_cache_policy():
    from threading import Lock

    from src.core.face_matcher import AccessCheckResult, CacheEntry, FaceMatcher

    a = engine()
    _, entries = crossing(a, identity=face(0.02))
    matcher = SimpleNamespace(
        _access_cache_lock=Lock(),
        access_cache={"CAM-G1:EMP-A": CacheEntry(True, "Được phép", "Kho", 1.6, "ACCESS_LEVEL", None)},
    )
    matcher.access_unavailable = FaceMatcher.access_unavailable.__get__(matcher)
    pipeline = SimpleNamespace(camera_code="CAM-G1", face_matcher=matcher, analysis_engine=a)
    pipeline._apply_access_decision = VideoPipeline._apply_access_decision.__get__(pipeline)
    pipeline._apply_roi_access_result = VideoPipeline._apply_roi_access_result.__get__(pipeline)
    fallback = VideoPipeline._roi_access_fallback.__get__(pipeline)
    assert isinstance(matcher.access_unavailable("CAM-G1", "EMP-A", 2.0, "timeout"), AccessCheckResult)
    assert step(a, 2.0, access_fallback=fallback)[0] == []
    assert a.roi_passes[entries[0]["pass_id"]].conclusion == "C1"


def test_fresh_entry_denial_can_override_cached_allow_after_loss():
    a = engine()
    _, entries = crossing(a, identity=face(0.02, allowed=True, checked=True), access_fallback=Mock())
    session = entries[0]["pass_id"]
    assert a.active_tracks[1].security_display_state == "AUTHORIZED"
    assert a.roi_passes[session].conclusion is None
    a.queue_roi_access_result(session, face(0.4, checked=True))
    alert, = step(a, 0.5)[0]
    assert alert.roi_session_id == session and alert.event_type == "UNAUTHORIZED_PERSON"
    assert step(a, 0.6)[0] == []


DISGUISE_BOX = BoundingBox(260, 70, 330, 250, confidence=0.8)


def _visible_unknown_pass(analysis):
    assert step(analysis, 0.0, [(1, DISGUISE_BOX)])[0] == []
    alert, = step(analysis, 2.0, [(1, DISGUISE_BOX)])[0]
    assert alert.event_type == "UNKNOWN_PERSON"
    assert analysis.roi_passes[alert.roi_session_id].conclusion == "C4"
    return alert.roi_session_id


def test_visible_c4_upgrades_to_disguised_once_in_the_same_pass():
    analysis = engine()
    pass_id = _visible_unknown_pass(analysis)
    person = analysis.active_tracks[1]
    person.is_facing_camera = True

    alert, = step(analysis, 4.5, [(1, DISGUISE_BOX)])[0]
    assert alert.event_type == "DISGUISED_PERSON"
    assert alert.roi_session_id == pass_id
    assert analysis.roi_passes[pass_id].conclusion == "C4"
    assert person.alert_disguised_sent
    assert step(analysis, 5.0, [(1, DISGUISE_BOX)])[0] == []
    # Same as main: a person who is still standing there after unknown_alert_cooldown gets one reminder alert.
    reminder, = step(analysis, 5.0 + analysis.unknown_alert_cooldown, [(1, DISGUISE_BOX)])[0]
    assert reminder.event_type == "DISGUISED_PERSON"


@pytest.mark.parametrize("blocked_by", ["no-evidence", "already-sent", "gate", "after-hours", "spoof", "outside"])
def test_visible_c4_disguise_upgrade_respects_evidence_and_existing_guards(blocked_by):
    analysis = engine()
    _visible_unknown_pass(analysis)
    person = analysis.active_tracks[1]
    person.is_facing_camera = None if blocked_by == "no-evidence" else True
    person.alert_disguised_sent = blocked_by == "already-sent"
    person.liveness_flagged = blocked_by == "spoof"
    if blocked_by == "gate":
        analysis.alert_gate = AlertGate(disguised=False)
    if blocked_by == "after-hours":
        analysis.is_after_hours = lambda *_: True
    # The size and dwell alone make this a candidate. An upgrade also needs disguise evidence.
    assert analysis._is_disguised_candidate(person, elapsed_in_roi=4.5)

    bbox = RIGHT if blocked_by == "outside" else DISGUISE_BOX
    out = step(analysis, 4.5, [(1, bbox)])[0]
    if blocked_by == "spoof":
        assert [a.event_type for a in out] == ["FACE_SPOOF"]
    else:
        assert out == []


@pytest.mark.parametrize("conclusion", ["C5", "C1"], ids=["lost", "allowed"])
def test_c5_and_allow_do_not_upgrade_to_disguised(conclusion):
    analysis = engine()
    if conclusion == "C1":
        analysis.associate_face(1, face(0.0, allowed=True, checked=True))
    assert step(analysis, 0.0, [(1, DISGUISE_BOX)])[0] == []
    if conclusion == "C5":
        alert, = step(analysis, 1.7)[0]
        assert alert.event_type == "UNKNOWN_PERSON" and FAST_PASS_REASON in alert.details
    roi_pass, = analysis.roi_passes.values()
    assert roi_pass.conclusion == conclusion
    person = analysis.active_tracks[1]
    # A later frame can contain pose evidence without a usable face.
    person.face_info = None
    person.face_detected = False
    person.is_facing_camera = True
    assert step(analysis, 4.5, [(1, DISGUISE_BOX)])[0] == []
    assert not person.alert_disguised_sent


def test_snapshot_for_alert_uses_annotated_frame_when_evidence_is_current_frame():
    from src.core.entity import SecurityAlertEvent

    raw_frame = np.zeros((480, 640, 3), dtype=np.uint8)
    annotated_frame = np.full((480, 640, 3), 200, dtype=np.uint8)
    pipeline = SimpleNamespace(
        _alert_snapshot_overrides={},
        roi_polygons=[],
        roi_polygon=ROI,
    )
    pipeline._snapshot_for_alert = VideoPipeline._snapshot_for_alert.__get__(pipeline)

    alert = SecurityAlertEvent(
        camera_code="CAM-G1",
        event_type="UNKNOWN_PERSON",
        track_id=1,
        evidence_frame=raw_frame,
        evidence_bbox=DISGUISE_BOX,
    )
    snap = pipeline._snapshot_for_alert(alert, annotated_frame, raw_frame=raw_frame, annotated_frame=annotated_frame)
    assert snap is annotated_frame


def test_snapshot_for_alert_draws_bbox_and_roi_on_earlier_evidence_frame():
    from src.core.entity import SecurityAlertEvent

    earlier_frame = np.full((480, 640, 3), 50, dtype=np.uint8)
    current_raw = np.full((480, 640, 3), 80, dtype=np.uint8)
    current_annotated = np.full((480, 640, 3), 200, dtype=np.uint8)
    pipeline = SimpleNamespace(
        _alert_snapshot_overrides={},
        roi_polygons=[],
        roi_polygon=ROI,
    )
    pipeline._snapshot_for_alert = VideoPipeline._snapshot_for_alert.__get__(pipeline)

    alert = SecurityAlertEvent(
        camera_code="CAM-G1",
        event_type="UNKNOWN_PERSON",
        track_id=7,
        evidence_frame=earlier_frame,
        evidence_bbox=DISGUISE_BOX,
    )
    snap = pipeline._snapshot_for_alert(
        alert, current_annotated, raw_frame=current_raw, annotated_frame=current_annotated
    )
    assert snap is not earlier_frame
    assert snap is not current_annotated
    # Raw earlier_frame must remain untouched; snap must have drawn ROI/bbox pixels.
    assert np.all(earlier_frame == 50)
    assert not np.array_equal(snap, earlier_frame)
    assert not np.array_equal(snap[DISGUISE_BOX.y1 : DISGUISE_BOX.y2, DISGUISE_BOX.x1 : DISGUISE_BOX.x2], 50)
