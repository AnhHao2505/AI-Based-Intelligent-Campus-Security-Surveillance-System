"""
V180: nghi ngờ người nấp sau người có quyền (TAILGATING_SUSPECTED). Khung người giả lập, không cần model.
"""
import json
from datetime import datetime, timedelta, timezone
from unittest.mock import MagicMock, patch

import numpy as np
import pytest

from src.config import settings
from src.core.entity import (
    BoundingBox, FaceDetectionResult, MotionResult, Point, SecurityAlertEvent, TrackedPerson,
)
from src.core.tailgating_detector import TailgatingDetector, TailgatingSuspicion
from src.pipeline.detection_settings import parse_detection_settings
from src.pipeline.runtime_config import apply_runtime_config
from src.pipeline.video_pipeline import VideoPipeline
from src.utils.geometry import is_point_in_polygon

W, H = 640, 480
FRAME = np.full((H, W, 3), 120, dtype=np.uint8)
ROI = [Point(20, 20), Point(620, 20), Point(620, 460), Point(20, 460)]

DEFAULTS = {
    "AI_TAILGATING_OCCLUSION_RATIO": 0.5,
    "AI_TAILGATING_MIN_DURATION_SECONDS": 1.0,
    "AI_TAILGATING_MIN_FRAMES": 5,
    "AI_TAILGATING_EDGE_MARGIN_RATIO": 0.3,
    "AI_TAILGATING_REAPPEAR_SECONDS": 2.0,
    "AI_TAILGATING_REAPPEAR_RADIUS_RATIO": 0.5,
    "AI_TAILGATING_COOLDOWN_SECONDS": 30.0,
    "AI_TAILGATING_GAP_TOLERANCE_SECONDS": 0.5,
    "AI_TAILGATING_BUFFER_MAX_IMAGES": 8,
    "AI_TAILGATING_BUFFER_TTL_SECONDS": 30.0,
    "AI_TRACK_DEDUP_FOOT_TOLERANCE": 0.15,
}


@pytest.fixture(autouse=True)
def default_parameters(monkeypatch):
    for name, value in DEFAULTS.items():
        monkeypatch.setattr(settings, name, value)


def _box(x1, y1, x2, y2):
    return BoundingBox(x1, y1, x2, y2, confidence=0.9)


def _person(tid, bbox, code=None, state="NEUTRAL", inherited=False):
    person = TrackedPerson(track_id=tid, bbox=bbox)
    if code:
        person.face_detected = True
        person.face_info = FaceDetectionResult(bbox=bbox, score=0.9, matched_code=code, is_authorized=True)
    person.security_display_state = state
    person.is_inherited_identity = inherited
    return person


def _run(detector, tracks, persons=None, frames=8, start=100.0, step=0.25, polygons=(ROI,), frame=FRAME):
    persons = persons or {}
    found = []
    for i in range(frames):
        found += detector.update(
            frame, tracks, persons,
            in_roi=lambda b: not polygons or any(is_point_in_polygon(b.bottom_center, p) for p in polygons),
            roi_polygons=list(polygons),
            current_time=start + i * step,
        )
    return found


# ---------------------------------------------------------------------------
# A. OCCLUSION
# ---------------------------------------------------------------------------

FRONT = _box(200, 100, 320, 440)
BACK = _box(230, 90, 330, 360)  # chân cao hơn 80px, bị khung trước phủ 87%


def _occlusion_persons(front=None, back=None):
    return {
        1: front or _person(1, FRONT, code="SE0001", state="AUTHORIZED"),
        2: back or _person(2, BACK, state="VERIFYING"),
    }


def test_occlusion_reported_when_all_conditions_hold():
    found = _run(TailgatingDetector(), [(1, FRONT), (2, BACK)], _occlusion_persons())

    assert len(found) == 1
    s = found[0]
    assert s.trigger == "OCCLUSION"
    assert s.track_ids == [1, 2] and s.suspect_track_id == 2
    assert s.front_identity_code == "SE0001"
    assert s.occlusion_ratio == pytest.approx(0.8667, abs=0.001)
    assert s.duration_seconds == pytest.approx(1.0)
    assert s.snapshot.shape == FRAME.shape and s.crop.shape == (270, 100, 3)


@pytest.mark.parametrize("front", [
    _person(1, FRONT, code="SE0001", state="VERIFYING"),
    _person(1, FRONT, code="SE0001", state="UNAUTHORIZED"),
    _person(1, FRONT, code="SE0001", state="AUTHORIZED", inherited=True),
    _person(1, FRONT, state="AUTHORIZED"),
], ids=["not-authorized", "unauthorized", "inherited-identity", "no-face"])
def test_a1_front_must_be_authorized_by_own_face(front):
    assert _run(TailgatingDetector(), [(1, FRONT), (2, BACK)], _occlusion_persons(front=front)) == []


@pytest.mark.parametrize("back", [
    _box(230, 100, 330, 470),  # chân thấp hơn người "trước": không phải đứng sau
    _box(230, 95, 330, 430),   # chân và chiều cao gần như nhau: không phải hai người trước sau
], ids=["feet-lower", "same-foot-position"])
def test_a2_back_person_must_stand_behind(back):
    persons = _occlusion_persons(back=_person(2, back))
    assert _run(TailgatingDetector(), [(1, FRONT), (2, back)], persons, polygons=()) == []


def test_a3_overlap_below_ratio_is_ignored():
    back = _box(290, 90, 390, 360)  # chỉ bị phủ 29%
    persons = _occlusion_persons(back=_person(2, back))
    assert _run(TailgatingDetector(), [(1, FRONT), (2, back)], persons) == []


def test_a4_back_person_with_own_face_is_ignored():
    persons = _occlusion_persons(back=_person(2, BACK, code="SE0002", state="AUTHORIZED"))
    assert _run(TailgatingDetector(), [(1, FRONT), (2, BACK)], persons) == []


def test_a4_inherited_identity_is_not_an_own_face_match():
    persons = _occlusion_persons(back=_person(2, BACK, code="SE0001", state="VERIFYING", inherited=True))
    assert len(_run(TailgatingDetector(), [(1, FRONT), (2, BACK)], persons)) == 1


def test_a4_needs_minimum_duration():
    # 8 frame nhưng chỉ 0.7 giây
    assert _run(TailgatingDetector(), [(1, FRONT), (2, BACK)], _occlusion_persons(), frames=8, step=0.1) == []


def test_a4_needs_minimum_frames():
    # 4 giây nhưng chỉ 4 frame
    assert _run(TailgatingDetector(), [(1, FRONT), (2, BACK)], _occlusion_persons(), frames=4, step=1.33) == []


BOTH = [(1, FRONT), (2, BACK)]


def test_a4_one_missed_frame_within_gap_still_reports():
    detector = TailgatingDetector()
    assert _run(detector, BOTH, _occlusion_persons(), frames=3, start=100.0) == []
    assert _run(detector, [(1, FRONT)], _occlusion_persons(), frames=1, start=100.75) == []
    # Frame hở không được cộng: tới 101.0 mới có 4 frame đủ điều kiện
    assert _run(detector, BOTH, _occlusion_persons(), frames=1, start=101.0) == []

    found = _run(detector, BOTH, _occlusion_persons(), frames=1, start=101.25)

    assert len(found) == 1
    # Thời gian vẫn tính từ lúc bắt đầu, không tính lại sau chỗ hở
    assert found[0].started_at == pytest.approx(100.0)
    assert found[0].duration_seconds == pytest.approx(1.25)


def test_a4_gap_longer_than_tolerance_restarts_counting():
    detector = TailgatingDetector()
    assert _run(detector, BOTH, _occlusion_persons(), frames=4, start=100.0) == []
    # Hở 3 frame: frame cuối cách lần đủ điều kiện gần nhất 0.75 giây > 0.5
    assert _run(detector, [(1, FRONT)], _occlusion_persons(), frames=3, start=101.0) == []
    assert _run(detector, BOTH, _occlusion_persons(), frames=4, start=101.75) == []

    found = _run(detector, BOTH, _occlusion_persons(), frames=1, start=102.75)

    assert [s.started_at for s in found] == [pytest.approx(101.75)]


def test_a4_zero_tolerance_requires_every_frame(monkeypatch):
    monkeypatch.setattr(settings, "AI_TAILGATING_GAP_TOLERANCE_SECONDS", 0.0)
    detector = TailgatingDetector()
    assert _run(detector, BOTH, _occlusion_persons(), frames=4, start=100.0) == []
    assert _run(detector, [(1, FRONT)], _occlusion_persons(), frames=1, start=101.0) == []
    assert _run(detector, BOTH, _occlusion_persons(), frames=4, start=101.25) == []


def test_back_person_outside_roi_is_ignored():
    roi = [Point(20, 400), Point(620, 400), Point(620, 460), Point(20, 460)]  # chỉ chân người trước ở trong
    assert _run(TailgatingDetector(), [(1, FRONT), (2, BACK)], _occlusion_persons(), polygons=(roi,)) == []


def test_occlusion_pair_reported_only_once_even_after_cooldown():
    found = _run(TailgatingDetector(), [(1, FRONT), (2, BACK)], _occlusion_persons(), frames=100, step=0.5)
    assert len(found) == 1


def test_cooldown_blocks_second_pair_until_it_expires():
    detector = TailgatingDetector()
    assert len(_run(detector, [(1, FRONT), (2, BACK)], _occlusion_persons(), start=100.0)) == 1

    persons = {1: _occlusion_persons()[1], 5: _person(5, BACK)}
    assert _run(detector, [(1, FRONT), (5, BACK)], persons, start=105.0) == []

    later = _run(detector, [(1, FRONT), (5, BACK)], persons, start=140.0)
    assert [s.track_ids for s in later] == [[1, 5]]


# ---------------------------------------------------------------------------
# B. SUDDEN_APPEARANCE
# ---------------------------------------------------------------------------

LEFT = _box(100, 150, 160, 350)
RIGHT = _box(480, 150, 540, 350)
MIDDLE = _box(290, 150, 350, 330)  # chân (320, 330): cách mọi mép > 0.3 x 180
CROWD = [(1, LEFT), (2, RIGHT)]


def _crowded_detector():
    detector = TailgatingDetector()
    assert _run(detector, CROWD, frames=4, start=100.0) == []
    return detector


def test_new_track_in_the_middle_of_a_crowded_roi_is_reported_once():
    detector = _crowded_detector()
    found = _run(detector, CROWD + [(3, MIDDLE)], frames=100, start=101.0, step=0.5)

    assert len(found) == 1
    s = found[0]
    assert s.trigger == "SUDDEN_APPEARANCE"
    assert s.track_ids == [3] and s.front_identity_code is None and s.occlusion_ratio is None
    assert s.appear_point == {"x": 0.5, "y": 0.6875}
    assert s.started_at == pytest.approx(101.0)
    assert s.crop.shape == (180, 60, 3)


def test_people_already_there_on_the_first_frame_are_not_new_appearances():
    assert _run(TailgatingDetector(), CROWD + [(3, MIDDLE)], frames=20) == []


def test_b1_only_one_other_person_in_roi():
    detector = TailgatingDetector()
    _run(detector, [(1, LEFT)], frames=4, start=100.0)
    assert _run(detector, [(1, LEFT), (3, MIDDLE)], start=101.0) == []


def test_b2_walking_in_from_the_roi_edge():
    edge = _box(10, 150, 70, 330)  # chân x=40, cách mép ROI 20px < 54px
    assert _run(_crowded_detector(), CROWD + [(3, edge)], start=101.0) == []


def test_b2_walking_in_from_the_frame_edge_without_roi():
    detector = TailgatingDetector()
    _run(detector, CROWD, frames=4, start=100.0, polygons=())
    edge = _box(0, 150, 60, 330)  # chân x=30, cách mép khung hình 30px < 54px
    assert _run(detector, CROWD + [(3, edge)], start=101.0, polygons=()) == []


def test_b3_id_switch_is_not_a_new_person():
    detector = TailgatingDetector()
    _run(detector, CROWD + [(4, MIDDLE)], frames=4, start=100.0)
    # Track 4 mất dấu, track 3 xuất hiện ngay tại đó
    assert _run(detector, CROWD + [(3, _box(295, 150, 355, 332))], start=101.0) == []


def test_b3_track_lost_long_ago_does_not_explain_the_new_one():
    detector = TailgatingDetector()
    _run(detector, CROWD + [(4, MIDDLE)], frames=4, start=100.0)
    _run(detector, CROWD, frames=4, start=101.0)
    assert len(_run(detector, CROWD + [(3, MIDDLE)], start=104.0)) == 1


def test_b4_flickering_detection_is_ignored():
    detector = _crowded_detector()
    assert _run(detector, CROWD + [(3, MIDDLE)], frames=3, start=101.0, step=0.6) == []
    assert _run(detector, CROWD, frames=10, start=103.0) == []


def test_b4_track_lost_briefly_keeps_counting():
    detector = _crowded_detector()
    new = CROWD + [(3, MIDDLE)]
    assert _run(detector, new, frames=3, start=101.0) == []
    assert _run(detector, CROWD, frames=1, start=101.75) == []
    assert _run(detector, new, frames=1, start=102.0) == []  # mới 4 frame

    found = _run(detector, new, frames=1, start=102.25)

    assert [s.track_ids for s in found] == [[3]]
    assert found[0].duration_seconds == pytest.approx(1.25)


def test_b4_track_lost_longer_than_gap_restarts_counting():
    detector = _crowded_detector()
    new = CROWD + [(3, MIDDLE)]
    assert _run(detector, new, frames=4, start=101.0) == []
    assert _run(detector, CROWD, frames=3, start=102.0) == []  # lần cuối thấy 101.75, hở 0.75 giây
    assert _run(detector, new, frames=4, start=102.75) == []

    found = _run(detector, new, frames=1, start=103.75)

    assert [s.track_ids for s in found] == [[3]]
    assert found[0].duration_seconds == pytest.approx(1.0)
    # Ảnh và mốc phát hiện vẫn là lần xuất hiện đầu tiên
    assert found[0].started_at == pytest.approx(101.0)


def test_b5_own_face_match_cancels():
    detector = _crowded_detector()
    persons = {3: _person(3, MIDDLE, code="SE0003")}
    assert _run(detector, CROWD + [(3, MIDDLE)], persons, start=101.0, frames=20) == []


def test_b5_waits_for_minimum_duration():
    detector = _crowded_detector()
    assert _run(detector, CROWD + [(3, MIDDLE)], frames=8, start=101.0, step=0.1) == []


def test_first_image_is_taken_before_bytetrack_assigns_an_id():
    detector = _crowded_detector()
    first_frame = np.full((H, W, 3), 33, dtype=np.uint8)
    assert _run(detector, CROWD + [(-1, MIDDLE)], frames=1, start=101.0, frame=first_frame) == []

    found = _run(detector, CROWD + [(3, MIDDLE)], start=101.25)

    assert len(found) == 1
    assert found[0].started_at == pytest.approx(101.0)
    assert int(found[0].snapshot[0, 0, 0]) == 33 and int(found[0].crop[0, 0, 0]) == 33


def test_image_buffer_is_bounded_and_expires(monkeypatch):
    monkeypatch.setattr(settings, "AI_TAILGATING_BUFFER_MAX_IMAGES", 3)
    detector = TailgatingDetector()
    strangers = [(-1, _box(20 + 60 * i, 150, 60 + 60 * i, 330)) for i in range(8)]
    _run(detector, strangers, frames=1, start=100.0)
    assert detector.buffered_image_count == 3

    _run(detector, [], frames=1, start=200.0)
    assert detector.buffered_image_count == 0


# ---------------------------------------------------------------------------
# Nối vào pipeline
# ---------------------------------------------------------------------------

VN_TZ = timezone(timedelta(hours=7))
NOON = datetime(2026, 12, 11, 12, 0, 0, tzinfo=VN_TZ).timestamp()
NIGHT = datetime(2026, 12, 11, 23, 0, 0, tzinfo=VN_TZ).timestamp()


def _pipeline():
    with patch("src.core.shared_face_cache.SharedFaceCache._refresh_cache_via_api", return_value=False):
        p = VideoPipeline(camera_code="CAM-TAILGATE-TEST", after_hour_start="22:00", after_hour_end="06:00",
                          enable_motion_gating=True)
    p.face_matcher.is_camera_public = MagicMock(return_value=False)
    p.face_matcher.get_camera_area_name = MagicMock(return_value="Phòng test")
    p.face_matcher.match_face = MagicMock(return_value=None)
    p.face_matcher.get_cached_access = MagicMock(return_value=None)
    p.motion_detector.detect = MagicMock(return_value=MotionResult(
        has_motion=True, has_motion_full=True, has_motion_roi=True, motion_area=5000,
        motion_boxes=[BoundingBox(100, 100, 220, 220)],
    ))
    p.human_detector.detect_and_track = MagicMock(return_value=[])
    p.face_detector.detect_best_face_in_crop = MagicMock(return_value=None)
    p.roi_polygon = list(ROI)
    # Executor giả: chỉ ghi lại việc được giao, không chạy (không gọi Backend). _shutdown phải là False thật
    p.io_executor = MagicMock(_shutdown=False)
    p.access_executor = MagicMock(_shutdown=False)
    p.access_log_executor = MagicMock(_shutdown=False)
    return p


def _drive_sudden_appearance(p, start=NOON):
    """Chạy pipeline thật: 2 người đứng sẵn, người thứ 3 hiện ra giữa ROI. Trả các cảnh báo đã đưa đi gửi."""
    returned = []
    with patch("src.pipeline.video_pipeline.incident_recording_manager"):
        for i in range(16):
            p.human_detector.detect_and_track.return_value = CROWD if i < 4 else CROWD + [(3, MIDDLE)]
            _, _, alerts = p.process_frame(FRAME, current_time=start + i * 0.25)
            returned += alerts
    dispatched = [c.args[1] for c in p.io_executor.submit.call_args_list
                  if c.args and c.args[0] == p._dispatch_alert_async]
    return returned, dispatched


def test_pipeline_does_nothing_when_camera_switch_is_off():
    p = _pipeline()
    p.apply_detection_settings(parse_detection_settings({"tailgating_alert_enabled": False})[0])
    p.tailgating_detector.update = MagicMock(return_value=[])

    _, dispatched = _drive_sudden_appearance(p)

    p.tailgating_detector.update.assert_not_called()
    assert [a for a in dispatched if a.event_type == "TAILGATING_SUSPECTED"] == []


def test_switch_is_off_by_default():
    assert parse_detection_settings({"day_enabled": True})[0].tailgating_alert_enabled is False
    assert parse_detection_settings({"tailgating_alert_enabled": True})[0].tailgating_alert_enabled is True


def test_pipeline_sends_suspicion_separately_from_incident_alerts():
    p = _pipeline()
    p.apply_detection_settings(parse_detection_settings({"tailgating_alert_enabled": True})[0])

    returned, dispatched = _drive_sudden_appearance(p)

    suspicions = [a for a in dispatched if a.event_type == "TAILGATING_SUSPECTED"]
    assert len(suspicions) == 1
    assert suspicions[0].trigger == "SUDDEN_APPEARANCE" and suspicions[0].track_ids == [3]
    # Không nằm trong danh sách cảnh báo sự cố (nên không kích hoạt ghi hình sự cố)
    assert [a for a in returned if a.event_type == "TAILGATING_SUSPECTED"] == []


@pytest.mark.parametrize("start, after_hours", [(NOON, False), (NIGHT, True)], ids=["day", "night"])
def test_payload_carries_the_after_hours_value_of_the_engine(start, after_hours):
    p = _pipeline()  # ngoài giờ: 22:00 -> 06:00
    p.apply_detection_settings(parse_detection_settings({"tailgating_alert_enabled": True})[0])

    _, dispatched = _drive_sudden_appearance(p, start)

    suspicions = [a for a in dispatched if a.event_type == "TAILGATING_SUSPECTED"]
    assert len(suspicions) == 1
    assert p.analysis_engine.last_after_hours is after_hours
    assert suspicions[0].to_dict()["after_hours"] is after_hours


def test_dispatch_uploads_snapshot_and_crop_then_sends_payload():
    p = _pipeline()
    p.io_executor = None
    p.upload_executor = None
    storage = MagicMock()
    storage.precompute_evidence_key.side_effect = lambda cam, tid, event_type="INCIDENT": (
        f"d/{cam}/{event_type}.jpg", f"security-evidence/d/{cam}/{event_type}.jpg", f"{event_type}.jpg", "d")
    storage.upload_frame_evidence_with_key.side_effect = lambda frame, cam, name, key, file_name, date: key
    p.storage_service = storage
    p.mqtt_client = MagicMock()
    alert = p._build_tailgating_alert(TailgatingSuspicion(
        trigger="OCCLUSION", track_ids=[1, 2], suspect_track_id=2, suspect_bbox=BACK, started_at=NOON,
        duration_seconds=1.25, snapshot=FRAME.copy(), crop=FRAME[90:360, 230:330].copy(),
        front_identity_code="SE0001", occlusion_ratio=0.86667,
    ))

    p._dispatch_alert_async(alert, p._snapshot_for_alert(alert, FRAME))

    sent: SecurityAlertEvent = p.mqtt_client.send_alert.call_args.args[0]
    payload = json.loads(json.dumps(sent.to_dict()))
    assert payload["event_type"] == "TAILGATING_SUSPECTED"
    assert payload["trigger"] == "OCCLUSION" and payload["track_ids"] == [1, 2]
    assert payload["front_identity_code"] == "SE0001" and payload["occlusion_ratio"] == 0.867
    assert payload["duration_seconds"] == 1.25
    assert payload["image_url"].endswith("/TAILGATING_SUSPECTED.jpg")
    assert payload["crop_image_url"].endswith("/TAILGATING_SUSPECTED_CROP.jpg")
    assert "crop_frame" not in payload and "appear_point" not in payload


def test_incident_alert_payload_has_no_tailgating_fields():
    payload = SecurityAlertEvent(camera_code="CAM", event_type="UNKNOWN_PERSON").to_dict()
    for key in ("trigger", "track_ids", "front_identity_code", "occlusion_ratio", "appear_point", "crop_image_url",
                "after_hours"):
        assert key not in payload


def test_runtime_config_updates_tailgating_parameters():
    values, errors = apply_runtime_config({"tailgating_occlusion_ratio": 0.7, "tailgating_min_frames": 9,
                                           "tailgating_gap_tolerance_seconds": 1.5})
    assert errors == []
    assert settings.AI_TAILGATING_GAP_TOLERANCE_SECONDS == 1.5
    assert settings.AI_TAILGATING_OCCLUSION_RATIO == 0.7
    assert settings.AI_TAILGATING_MIN_FRAMES == 9
