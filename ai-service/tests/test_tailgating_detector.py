"""
Co-Moving Wake & Shadow Tracking (TAILGATING_SUSPECTED & TAILGATING_RESOLVED).
Kiểm thử 2 mẫu phát hiện (SWALLOWED, PEEL_OFF; TRAILING đã bỏ 17/12/2026), lọc báo giả,
bắc cầu cụm nhóm, cửa sổ gom đoàn, đối soát thu hồi và tích hợp VideoPipeline.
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
from src.core.tailgating_detector import (
    REASON_AUTHORIZED_LATE,
    REASON_SUPERSEDED_BY_INCIDENT,
    TRIGGER_PEEL_OFF,
    TRIGGER_SWALLOWED,
    TailgatingDetector,
    TailgatingSuspicion,
)
from src.pipeline.detection_settings import parse_detection_settings
from src.pipeline.runtime_config import apply_runtime_config
from src.pipeline.video_pipeline import VideoPipeline
from src.utils.geometry import is_point_in_polygon

W, H = 640, 480
FRAME = np.full((H, W, 3), 120, dtype=np.uint8)
ROI = [Point(20, 20), Point(620, 20), Point(620, 460), Point(20, 460)]

DEFAULTS = {
    "AI_TAILGATING_OCCLUSION_RATIO": 0.25,
    "AI_TAILGATING_MIN_DURATION_SECONDS": 1.0,
    "AI_TAILGATING_MIN_FRAMES": 5,
    "AI_TAILGATING_REAPPEAR_SECONDS": 2.0,
    "AI_TAILGATING_REAPPEAR_RADIUS_RATIO": 0.5,
    "AI_TAILGATING_COOLDOWN_SECONDS": 30.0,
    "AI_TAILGATING_GAP_TOLERANCE_SECONDS": 0.5,
    "AI_TAILGATING_MOTION_WINDOW_SECONDS": 1.2,
    "AI_TAILGATING_MIN_MOVE_RATIO": 0.20,
    "AI_TAILGATING_MIN_COSINE": 0.60,
    "AI_TAILGATING_TRAILING_RADIUS_RATIO": 0.95,
    "AI_TAILGATING_CLUSTER_LINK_RADIUS_RATIO": 0.90,
    "AI_TAILGATING_PEEL_OFF_RADIUS_RATIO": 0.65,
    "AI_TAILGATING_LEAD_EXIT_GRACE_SECONDS": 1.5,
    "AI_TAILGATING_SWALLOW_WINDOW_SECONDS": 1.5,
    "AI_TAILGATING_SWALLOW_CREDIT_SECONDS": 5.0,
    "AI_TAILGATING_GROUP_BURST_SECONDS": 5.0,
    "AI_TAILGATING_BUFFER_MAX_IMAGES": 8,
    "AI_TRACK_DEDUP_FOOT_TOLERANCE": 0.15,
}


@pytest.fixture(autouse=True)
def default_parameters(monkeypatch):
    for name, value in DEFAULTS.items():
        monkeypatch.setattr(settings, name, value)


def _box(x1, y1, x2, y2, *, object_type="person"):
    return BoundingBox(x1, y1, x2, y2, confidence=0.9, object_type=object_type)


def _shift(bbox: BoundingBox, dx: float, dy: float = 0.0) -> BoundingBox:
    return BoundingBox(
        bbox.x1 + dx, bbox.y1 + dy, bbox.x2 + dx, bbox.y2 + dy,
        confidence=bbox.confidence, class_id=bbox.class_id,
        class_name=bbox.class_name, object_type=bbox.object_type,
    )


def _person(tid, bbox, code=None, state="NEUTRAL", inherited=False, object_type="person", is_authorized=True):
    person = TrackedPerson(track_id=tid, bbox=bbox, object_type=object_type)
    if code:
        person.face_detected = True
        person.face_info = FaceDetectionResult(
            bbox=bbox, score=0.9, matched_code=code, is_authorized=is_authorized,
            access_checked=is_authorized, is_inherited=inherited,
        )
    person.security_display_state = state
    person.is_inherited_identity = inherited
    return person


def _step(detector, tracks, persons=None, t=100.0, polygons=(ROI,), frame=FRAME):
    return detector.update(
        frame, tracks, persons or {},
        in_roi=lambda b: not polygons or any(is_point_in_polygon(b.bottom_center, p) for p in polygons),
        roi_polygons=list(polygons),
        current_time=t,
    )


def _walk_pair(
    detector, lead_start, back_start, *,
    dx_per_frame=20.0, dy_per_frame=0.0, frames=10, step=0.25, start=100.0,
    lead_code="SE0001", lead_state="AUTHORIZED", back_code=None, back_state="VERIFYING",
    lead_inherited=False, back_inherited=False, back_object_type="person", polygons=(ROI,),
):
    found = []
    for i in range(frames):
        lb = _shift(lead_start, dx_per_frame * i, dy_per_frame * i)
        bb = _shift(back_start, dx_per_frame * i, dy_per_frame * i)
        persons = {
            1: _person(1, lb, code=lead_code, state=lead_state, inherited=lead_inherited),
            2: _person(2, bb, code=back_code, state=back_state, inherited=back_inherited, object_type=back_object_type),
        }
        found.extend(_step(detector, [(1, lb), (2, bb)], persons, t=start + i * step, polygons=polygons))
    return found


def _swallow(
    detector, *, start=100.0, lead_tid=1, back_tid=2, lead_code="SE0001", lead_inherited=False,
    back_code=None, back_state="VERIFYING", back_inherited=False,
):
    """B đi sát sau người có quyền 4 frame rồi nấp kín mất khung 4 frame trong khi người dẫn vẫn đi -> SWALLOWED."""
    lead0 = _box(160, 150, 220, 350)
    back0 = _box(130, 150, 190, 350)
    found = []
    for i in range(8):
        lb = _shift(lead0, 18.0 * i)
        tracks = [(lead_tid, lb)]
        persons = {lead_tid: _person(lead_tid, lb, code=lead_code, state="AUTHORIZED", inherited=lead_inherited)}
        if i < 4:
            bb = _shift(back0, 18.0 * i)
            tracks.append((back_tid, bb))
            persons[back_tid] = _person(back_tid, bb, code=back_code, state=back_state, inherited=back_inherited)
        found.extend(_step(detector, tracks, persons, t=start + i * 0.25))
    return found


# ---------------------------------------------------------------------------
# 1. TRAILING đã bỏ (17/12/2026) + chống báo giả
# ---------------------------------------------------------------------------

# Cao 200px; hai người đi sang phải cách chân 80px (< 0.95*200) nhưng hai box gần như KHÔNG đè nhau (x: 160..220 vs 80..140)
HIGH_LEAD = _box(160, 150, 220, 350)
HIGH_BACK = _box(80, 150, 140, 350)


@pytest.mark.parametrize("lead, back, dx, dy", [
    (HIGH_LEAD, HIGH_BACK, 18.0, 0.0),                               # góc cao, không đè khung
    (_box(260, 210, 340, 410), _box(265, 250, 335, 440), 0.0, -15.0),  # đi ra xa camera
    (_box(200, 120, 300, 420), _box(260, 100, 340, 350), 16.0, 0.0),   # góc thấp, đè khung 46%
])
def test_trailing_behind_without_hiding_no_longer_triggers(lead, back, dx, dy):
    # Chỉ đi bám sát phía sau (không nấp kín, không tách ra từ khung người dẫn) không còn là sự cố trà trộn
    found = _walk_pair(TailgatingDetector(), lead, back, dx_per_frame=dx, dy_per_frame=dy, frames=10)
    assert found == []


def test_stationary_people_chatting_do_not_trigger():
    # Hai người đứng yên đè nhau 87% -> không phải đang di chuyển đi qua vùng giám sát
    lead = _box(200, 100, 320, 440)
    back = _box(230, 90, 330, 360)
    found = _walk_pair(TailgatingDetector(), lead, back, dx_per_frame=0.0, dy_per_frame=0.0, frames=12)
    assert found == []


def test_opposite_direction_passersby_do_not_trigger():
    detector = TailgatingDetector()
    found = []
    for i in range(12):
        lb = _shift(_box(100, 150, 160, 350), 22.0 * i)
        bb = _shift(_box(360, 150, 420, 350), -22.0 * i)
        persons = {
            1: _person(1, lb, code="SE0001", state="AUTHORIZED"),
            2: _person(2, bb, state="VERIFYING"),
        }
        found.extend(_step(detector, [(1, lb), (2, bb)], persons, t=100.0 + i * 0.25))
    assert found == []


def test_animal_track_is_filtered_out():
    detector = TailgatingDetector()
    lead0, back0 = _box(160, 150, 220, 350), _box(90, 150, 150, 350)
    found = []
    for i in range(8):
        lb = _shift(lead0, 18.0 * i)
        tracks = [(1, lb)]
        persons = {1: _person(1, lb, code="SE0001", state="AUTHORIZED")}
        if i < 4:  # động vật đi sát rồi khuất sau người có quyền: không phải SWALLOWED
            bb = _shift(_box(back0.x1, back0.y1, back0.x2, back0.y2, object_type="animal"), 18.0 * i)
            tracks.append((2, bb))
            persons[2] = _person(2, bb, object_type="animal")
        found.extend(_step(detector, tracks, persons, t=100.0 + i * 0.25))
    assert found == []


def test_double_box_glitch_is_ignored():
    lead = _box(200, 150, 260, 350)
    glitch = _box(203, 152, 262, 352)
    found = _walk_pair(TailgatingDetector(), lead, glitch, dx_per_frame=18.0, frames=10)
    assert found == []


def test_inherited_identity_can_be_seed_and_does_not_protect_suspect():
    # 16/12/2026: người dẫn đường mang danh tính kế thừa AUTHORIZED cũng được làm seed (nới để dễ bắt);
    # người bị nghi ngờ mang danh tính kế thừa vẫn bị bắt
    found_inherited_seed = _swallow(TailgatingDetector(), lead_inherited=True)
    assert len(found_inherited_seed) == 1
    assert found_inherited_seed[0].trigger == TRIGGER_SWALLOWED

    found_inherited_suspect = _swallow(
        TailgatingDetector(), back_code="SE0001", back_state="AUTHORIZED", back_inherited=True,
    )
    assert len(found_inherited_suspect) == 1
    assert found_inherited_suspect[0].trigger == TRIGGER_SWALLOWED


def _swallow_with_back(back0, detector=None):
    """Như _swallow nhưng chọn vị trí người sau: ghi cover của khung cuối so với người dẫn."""
    detector = detector or TailgatingDetector()
    lead0 = _box(160, 150, 220, 350)
    found = []
    for i in range(8):
        lb = _shift(lead0, 18.0 * i)
        tracks = [(1, lb)]
        persons = {1: _person(1, lb, code="SE0001", state="AUTHORIZED")}
        if i < 4:
            bb = _shift(back0, 18.0 * i)
            tracks.append((2, bb))
            persons[2] = _person(2, bb, state="VERIFYING")
        found.extend(_step(detector, tracks, persons, t=100.0 + i * 0.25))
    return found


def test_swallowed_requires_real_cover_by_lead():
    # 20/12/2026 CAM-0016 14:44 #229: đi lướt cạnh người dẫn (che 0.22) rồi ra cửa mất dấu -> từng bị báo "nấp kín"
    side_by_side = _swallow_with_back(_box(115, 150, 175, 350))   # che 15/60 = 0.25 < 0.30
    assert [f for f in side_by_side if f.trigger == TRIGGER_SWALLOWED] == []

    hidden = _swallow_with_back(_box(130, 150, 190, 350))         # che 30/60 = 0.50 >= 0.30
    assert len(hidden) == 1 and hidden[0].trigger == TRIGGER_SWALLOWED


def test_no_bridging_through_an_unverified_middle_person():
    """
    Nhóm 3 người đi sang phải:
      1 (AUTHORIZED đi đầu) -> 2 (VERIFYING đi giữa cách #1 100px) -> 3 (lạ bám sau #2 100px).
    18/12: bỏ bắc cầu -> #2 chưa xác thực không làm người dẫn; #3 xa #1 200px (> 0.95*200=190px) nên nấp sau #2
    không thành trà trộn (người dẫn bắt buộc phải có quyền).
    """
    detector = TailgatingDetector()
    p1_0 = _box(260, 150, 320, 350)
    p2_0 = _box(160, 150, 220, 350)
    p3_0 = _box(60, 150, 120, 350)
    found = []
    # Cụm (và cầu nối #2) chỉ hình thành khi đủ mẫu vận tốc (~frame 3) -> #3 đi cùng 6 frame rồi mới nấp
    for i in range(10):
        b1 = _shift(p1_0, 18.0 * i)
        b2 = _shift(p2_0, 18.0 * i)
        tracks = [(1, b1), (2, b2)]
        persons = {
            1: _person(1, b1, code="SE0001", state="AUTHORIZED"),
            2: _person(2, b2, state="VERIFYING"),  # #2 chưa khớp mặt, chỉ là cầu nối
        }
        if i < 6:
            b3 = _shift(p3_0, 18.0 * i)
            tracks.append((3, b3))
            persons[3] = _person(3, b3, state="VERIFYING")
        found.extend(_step(detector, tracks, persons, t=100.0 + i * 0.25))

    assert found == []


# ---------------------------------------------------------------------------
# 2. SWALLOWED & PEEL_OFF + SwallowCredit chống bắn kép
# ---------------------------------------------------------------------------

def test_swallowed_captures_best_frame_when_tailgater_hides_behind_moving_lead():
    detector = TailgatingDetector()
    lead0 = _box(160, 150, 220, 350)
    back0 = _box(130, 150, 190, 350)
    clear_frame = np.full((H, W, 3), 77, dtype=np.uint8)

    # 4 frame đầu: cả 2 đi sát nhau sang phải; frame thứ 4 (t=100.75) rõ nhất
    for i in range(4):
        lb = _shift(lead0, 18.0 * i)
        bb = _shift(back0, 18.0 * i)
        f = clear_frame if i == 3 else FRAME
        persons = {
            1: _person(1, lb, code="SE0001", state="AUTHORIZED"),
            2: _person(2, bb, state="VERIFYING"),
        }
        assert _step(detector, [(1, lb), (2, bb)], persons, t=100.0 + i * 0.25, frame=f) == []

    # Từ t=101.0 -> 101.75: #2 lách nấp kín mất box, #1 vẫn tiếp tục đi trong ROI
    emitted = []
    for i in range(4, 8):
        lb = _shift(lead0, 18.0 * i)
        persons = {1: _person(1, lb, code="SE0001", state="AUTHORIZED")}
        emitted.extend(_step(detector, [(1, lb)], persons, t=100.0 + i * 0.25, frame=FRAME))

    assert len(emitted) == 1
    s = emitted[0]
    assert s.trigger == TRIGGER_SWALLOWED
    assert s.suspect_track_id == 2
    assert s.front_identity_code == "SE0001"
    # Dùng đúng ảnh chụp rõ nhất trước khi bị nuốt bóng
    assert int(s.snapshot[0, 0, 0]) == 77
    assert s.crop is not None and int(s.crop[0, 0, 0]) == 77


def test_swallow_credit_links_peel_off_without_duplicate_card_and_allows_late_resolve():
    detector = TailgatingDetector()
    lead0 = _box(160, 150, 220, 350)
    back0 = _box(130, 150, 190, 350)

    # Đi cùng 4 frame -> mất bóng 4 frame (nổ SWALLOWED)
    for i in range(4):
        lb, bb = _shift(lead0, 18.0 * i), _shift(back0, 18.0 * i)
        persons = {1: _person(1, lb, code="SE0001", state="AUTHORIZED"), 2: _person(2, bb)}
        _step(detector, [(1, lb), (2, bb)], persons, t=100.0 + i * 0.25)

    swallowed = []
    for i in range(4, 8):
        lb = _shift(lead0, 18.0 * i)
        persons = {1: _person(1, lb, code="SE0001", state="AUTHORIZED")}
        swallowed.extend(_step(detector, [(1, lb)], persons, t=100.0 + i * 0.25))
    assert len(swallowed) == 1
    original_event_id = swallowed[0].event_id

    # Sau 0.5s: kẻ gian tách ra khỏi #1 với track_id mới = 99 -> tiêu thụ credit, KHÔNG bắn thẻ PEEL_OFF thứ 2
    peel_emitted = []
    for k in range(8):
        idx = 8 + k
        lb = _shift(lead0, 18.0 * idx)
        pb = _shift(lead0, 18.0 * idx - 25.0)  # tách ngay sát sau #1
        persons = {
            1: _person(1, lb, code="SE0001", state="AUTHORIZED"),
            99: _person(99, pb, state="VERIFYING"),
        }
        peel_emitted.extend(_step(detector, [(1, lb), (99, pb)], persons, t=100.0 + idx * 0.25))
    assert peel_emitted == []

    # Sau đó track #99 lộ mặt hợp lệ -> vẫn thu hồi được đúng event_id của thẻ SWALLOWED ban đầu!
    persons_auth = {
        1: _person(1, _shift(lead0, 18.0 * 15), code="SE0001", state="AUTHORIZED"),
        99: _person(99, _shift(lead0, 18.0 * 15 - 25.0), code="SE0099", state="AUTHORIZED"),
    }
    resolutions = detector.reconcile_resolutions(persons_auth, set(), 104.0)
    assert len(resolutions) == 1
    assert resolutions[0].target_event_id == original_event_id
    assert resolutions[0].reason == REASON_AUTHORIZED_LATE
    assert resolutions[0].user_code == "SE0099"


def test_peel_off_from_moving_single_lead_is_detected_even_when_moving_away():
    detector = TailgatingDetector()
    lead0 = _box(120, 150, 180, 350)

    # 4 frame khởi động: chỉ có 1 mình #1 đi vào ROI (vượt _STARTUP_WARMUP_FRAMES=3 và đủ vector chuyển động)
    for i in range(4):
        lb = _shift(lead0, 18.0 * i)
        assert _step(detector, [(1, lb)], {1: _person(1, lb, code="SE0001", state="AUTHORIZED")}, t=100.0 + i * 0.25) == []

    # Frame 4 (t=101.0): #5 tách ra trực tiếp từ hộp giới hạn của #1 rồi đi chậm lại / lệch hẳn ra phía sau (> 1.0*H)
    emitted = []
    lb_birth = _shift(lead0, 18.0 * 4)
    peel_birth = _box(lb_birth.x1 - 20, 150, lb_birth.x2 - 20, 350)  # chồng > 60% lên #1 lúc vừa tách
    for k in range(6):
        t = 101.0 + k * 0.25
        lb = _shift(lead0, 18.0 * (4 + k))
        pb = _shift(peel_birth, 2.0 * k)  # tụt dần ra xa #1 sau khi tách (không còn ở trong vùng trailing)
        persons = {1: _person(1, lb, code="SE0001", state="AUTHORIZED"), 5: _person(5, pb, state="VERIFYING")}
        emitted.extend(_step(detector, [(1, lb), (5, pb)], persons, t=t))

    assert len(emitted) == 1
    assert emitted[0].trigger == TRIGGER_PEEL_OFF
    assert emitted[0].suspect_track_id == 5
    assert emitted[0].front_identity_code == "SE0001"


# ---------------------------------------------------------------------------
# 3. Cửa sổ gom đoàn 5s, Cooldown 30s & Mở khoá cooldown khi thu hồi hết
# ---------------------------------------------------------------------------

def test_group_burst_allows_second_tailgater_within_5s_then_cooldown_blocks():
    detector = TailgatingDetector()
    # Hai người sau khác kích thước, cùng bị người dẫn che >= 0.30 ở frame cuối (SWALLOWED cần che thật)
    lead0 = _box(220, 150, 280, 420)
    b1_0 = _box(205, 150, 265, 350)
    b2_0 = _box(185, 230, 245, 380)

    emitted = []
    # Chạy 36 frame (t=100.0 -> 108.75, polygons=() để cả khung hình là vùng giám sát); cả 3 người đi sát sau #1 từ đầu
    for i in range(36):
        t = 100.0 + i * 0.25
        lb = _shift(lead0, 14.0 * i)
        tracks = [(1, lb)]
        persons = {1: _person(1, lb, code="SE0001", state="AUTHORIZED")}
        if i <= 8:
            # Mất khung từ t=102.25 -> SWALLOWED ở t=102.75 (mở cửa sổ gom đoàn)
            bb1 = _shift(b1_0, 14.0 * i)
            tracks.append((2, bb1))
            persons[2] = _person(2, bb1)
        if i <= 14:
            # Mất khung từ t=103.75 -> SWALLOWED ở t=104.25, vẫn trong cửa sổ gom đoàn 5.0s
            bb2 = _shift(b2_0, 14.0 * i)
            tracks.append((3, bb2))
            persons[3] = _person(3, bb2)
        if i <= 29:
            # Mất khung từ t=107.5 -> đủ điều kiện ở t=108.0 (> 5.0s sau burst_started_at=102.75) -> bị cooldown chặn
            bb3 = _shift(_box(130, 150, 190, 350), 14.0 * i)
            tracks.append((4, bb3))
            persons[4] = _person(4, bb3)
        emitted.extend(_step(detector, tracks, persons, t=t, polygons=()))

    suspects = [s.suspect_track_id for s in emitted]
    assert 2 in suspects and 3 in suspects
    assert 4 not in suspects


def test_full_resolution_unlocks_camera_cooldown_immediately():
    detector = TailgatingDetector()
    found = _swallow(detector, start=100.0)
    assert len(found) == 1
    assert detector._burst_started_at is not None

    # Track 2 lộ mặt AUTHORIZED -> thu hồi hết đợt -> mở khoá cooldown ngay lập tức
    res = detector.reconcile_resolutions(
        {2: _person(2, HIGH_BACK, code="SE0002", state="AUTHORIZED")}, set(), 103.0
    )
    assert len(res) == 1 and res[0].reason == REASON_AUTHORIZED_LATE
    assert detector._burst_started_at is None

    # Có ngay kẻ trà trộn mới ở t=105s (trước cooldown 30s) vẫn bắt được ngay!
    found2 = _swallow(detector, start=105.0, lead_tid=10, back_tid=20)
    assert len(found2) == 1 and found2[0].suspect_track_id == 20


# ---------------------------------------------------------------------------
# 4. Tích hợp VideoPipeline & luồng TAILGATING_RESOLVED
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
    p.io_executor = MagicMock(_shutdown=False)
    p.access_executor = MagicMock(_shutdown=False)
    p.access_log_executor = MagicMock(_shutdown=False)
    return p


def _drive_tailgating_in_pipeline(p, start=NOON):
    """
    Giả lập track #1 đã quét mặt AUTHORIZED đi trước; từ frame 4, track #2 tách ra từ khung của #1 rồi tụt lại
    phía sau (PEEL_OFF) trong pipeline thật.
    """
    returned = []
    p.face_matcher.check_camera_access = MagicMock(
        return_value=(True, "Cho phép", "ASSIGNED_PERSONNEL", "Phòng test", None)
    )
    p.access_executor.submit.side_effect = lambda fn, *a, **kw: fn(*a, **kw)
    lead_box = _shift(HIGH_LEAD, 0.0)
    birth = _shift(lead_box, 18.0 * 4 - 20.0)
    with patch("src.pipeline.video_pipeline.incident_recording_manager"):
        for i in range(10):
            lb = _shift(lead_box, 18.0 * i)
            bb = _shift(birth, 2.0 * (i - 4)) if i >= 4 else None
            if 1 not in p.analysis_engine.active_tracks:
                p.analysis_engine.active_tracks[1] = _person(1, lb, code="SE0001", state="AUTHORIZED")
            else:
                p.analysis_engine.active_tracks[1].face_detected = True
                p.analysis_engine.active_tracks[1].face_info = FaceDetectionResult(
                    bbox=lb, score=0.9, matched_code="SE0001", is_authorized=True, access_checked=True,
                )
                p.analysis_engine.active_tracks[1].security_display_state = "AUTHORIZED"
            p.human_detector.detect_and_track.return_value = [(1, lb)] + ([(2, bb)] if bb is not None else [])
            _, _, alerts = p.process_frame(FRAME, current_time=start + i * 0.25)
            returned.extend(alerts)
    dispatched = [
        c.args[1] for c in p.io_executor.submit.call_args_list
        if c.args and c.args[0] == p._dispatch_alert_async
    ]
    return returned, dispatched


def test_pipeline_does_nothing_when_camera_switch_is_off():
    p = _pipeline()
    p.apply_detection_settings(parse_detection_settings({"tailgating_alert_enabled": False})[0])
    p.tailgating_detector.update = MagicMock(return_value=[])

    _, dispatched = _drive_tailgating_in_pipeline(p)

    p.tailgating_detector.update.assert_not_called()
    assert [a for a in dispatched if a.event_type == "TAILGATING"] == []


def test_switch_is_off_by_default():
    assert parse_detection_settings({"day_enabled": True})[0].tailgating_alert_enabled is False
    assert parse_detection_settings({"tailgating_alert_enabled": True})[0].tailgating_alert_enabled is True


def test_pipeline_sends_tailgating_incident_and_sets_osd_active():
    for start, after_hours in ((NOON, False), (NIGHT, True)):
        p = _pipeline()
        p.apply_detection_settings(parse_detection_settings({"tailgating_alert_enabled": True})[0])
        returned, dispatched = _drive_tailgating_in_pipeline(p, start=start)

        incidents = [a for a in dispatched if a.event_type == "TAILGATING"]
        assert len(incidents) == 1
        assert incidents[0].trigger == TRIGGER_PEEL_OFF
        assert incidents[0].track_ids == [1, 2]
        assert incidents[0].roi_session_id == incidents[0].event_id
        assert incidents[0].to_dict()["after_hours"] is after_hours
        assert len([a for a in returned if a.event_type == "TAILGATING"]) == 1
        assert p.analysis_engine.active_tracks[2].tailgating_active is True
        assert p.analysis_engine.active_tracks[2].tailgating_front_track_id == 1


def test_pipeline_attaches_supersedes_session_id_and_emits_authorized_identity_update():
    p = _pipeline()
    p.apply_detection_settings(parse_detection_settings({
        "tailgating_alert_enabled": True,
        "unauthorized_alert_enabled": True,
    })[0])
    p.mqtt_client = MagicMock()
    p.storage_service = None

    _, dispatched = _drive_tailgating_in_pipeline(p, start=NOON)
    tg_alerts = [a for a in dispatched if a.event_type == "TAILGATING"]
    assert len(tg_alerts) == 1
    target_event_id = tg_alerts[0].event_id

    # Khi track #2 nổ sự cố đỏ định danh ở frame sau -> gắn supersedes_session_id = target_event_id
    red_alert = SecurityAlertEvent(camera_code="CAM-TAILGATE-TEST", event_type="UNAUTHORIZED_PERSON", track_id=2)
    gated = [red_alert]
    p._reconcile_tailgating_resolutions(gated, NOON + 3.0)
    assert red_alert.supersedes_session_id == target_event_id

    # Trường hợp khác: xác minh muộn AUTHORIZED -> gửi IDENTITY_UPDATE (AUTHORIZED) mang roi_session_id
    p2 = _pipeline()
    p2.apply_detection_settings(parse_detection_settings({"tailgating_alert_enabled": True})[0])
    _, d2 = _drive_tailgating_in_pipeline(p2, start=NOON)
    tg2 = [a for a in d2 if a.event_type == "TAILGATING"][0]
    track2 = p2.analysis_engine.active_tracks[2]
    track2.face_detected = True
    track2.is_inherited_identity = False
    track2.face_info = FaceDetectionResult(
        bbox=HIGH_BACK, score=0.92, matched_code="NV002", matched_name="Bình", is_authorized=True, access_checked=True
    )
    track2.security_display_state = "AUTHORIZED"
    auth_out = []
    p2._reconcile_tailgating_resolutions(auth_out, NOON + 3.0)
    assert len(auth_out) == 1
    assert auth_out[0].event_type == "IDENTITY_UPDATE"
    assert auth_out[0].identity_outcome == "AUTHORIZED"
    assert auth_out[0].roi_session_id == tg2.event_id
    assert auth_out[0].user_code == "NV002"


def test_pipeline_unknown_person_does_not_supersede_tailgating():
    p = _pipeline()
    p.apply_detection_settings(parse_detection_settings({
        "tailgating_alert_enabled": True,
        "unknown_alert_enabled": True,
    })[0])
    _, dispatched = _drive_tailgating_in_pipeline(p, start=NOON)
    assert len([a for a in dispatched if a.event_type == "TAILGATING"]) == 1

    unk = SecurityAlertEvent(camera_code="CAM-TAILGATE-TEST", event_type="UNKNOWN_PERSON", track_id=2)
    out = [unk]
    p._reconcile_tailgating_resolutions(out, NOON + 3.0)
    assert unk.supersedes_session_id is None
    assert p.tailgating_detector.active_alert_sessions()[2] == [a for a in dispatched if a.event_type == "TAILGATING"][0].event_id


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
        trigger=TRIGGER_PEEL_OFF, track_ids=[1, 2], suspect_track_id=2, suspect_bbox=HIGH_BACK, started_at=NOON,
        duration_seconds=1.25, snapshot=FRAME.copy(), crop=FRAME[150:350, 80:140].copy(),
        front_identity_code="SE0001", occlusion_ratio=0.0,
    ))

    p._dispatch_alert_async(alert, p._snapshot_for_alert(alert, FRAME))

    sent: SecurityAlertEvent = p.mqtt_client.send_alert.call_args.args[0]
    payload = json.loads(json.dumps(sent.to_dict()))
    assert payload["event_type"] == "TAILGATING"
    assert payload["trigger"] == TRIGGER_PEEL_OFF and payload["track_ids"] == [1, 2]
    assert payload["front_identity_code"] == "SE0001" and payload["occlusion_ratio"] == 0.0
    assert payload["duration_seconds"] == 1.25
    assert payload["image_url"].endswith("/TAILGATING.jpg")
    assert payload["crop_image_url"].endswith("/TAILGATING_CROP.jpg")
    assert "crop_frame" not in payload and "target_event_id" not in payload


def test_incident_alert_payload_has_no_tailgating_fields():
    payload = SecurityAlertEvent(camera_code="CAM", event_type="UNKNOWN_PERSON").to_dict()
    for key in ("trigger", "track_ids", "front_identity_code", "occlusion_ratio", "appear_point",
                "crop_image_url", "after_hours", "target_event_id", "resolution_reason"):
        assert key not in payload


def test_runtime_config_updates_tailgating_parameters():
    _, errors = apply_runtime_config({
        "tailgating_occlusion_ratio": 0.35,
        "tailgating_min_frames": 9,
        "tailgating_gap_tolerance_seconds": 1.5,
    })
    assert errors == []
    assert settings.AI_TAILGATING_GAP_TOLERANCE_SECONDS == 1.5
    assert settings.AI_TAILGATING_OCCLUSION_RATIO == 0.35
    assert settings.AI_TAILGATING_MIN_FRAMES == 9


def test_visualizer_draws_english_tailgate_lost_track_and_suspicious_object_labels():
    from src.utils.visualizer import FrameVisualizer
    frame = np.zeros((480, 640, 3), dtype=np.uint8)
    front = _person(1, BoundingBox(200, 140, 300, 360), code="SE0001", state="AUTHORIZED")
    tail = _person(2, BoundingBox(220, 145, 320, 365), state="VERIFYING")
    tail.tailgating_active = True
    tail.tailgating_trigger = TRIGGER_PEEL_OFF
    tail.tailgating_front_track_id = 1
    with patch("src.utils.visualizer.cv2.putText") as put_text:
        FrameVisualizer.draw_tracked_persons(frame.copy(), [front, tail], only_in_roi=False)
        labels = [c.args[1] for c in put_text.call_args_list]
        assert "#2 TAILGATE" in labels

    with patch("src.utils.visualizer.cv2.putText") as put_text:
        FrameVisualizer.draw_fast_pass_markers(frame.copy(), [{"bbox": BoundingBox(100, 100, 180, 220)}])
        assert put_text.call_args_list[0].args[1] == "Lost track before finish verifying"

    with patch("src.utils.visualizer.cv2.putText") as put_text:
        FrameVisualizer.draw_motion_boxes(frame.copy(), [BoundingBox(100, 100, 180, 180)])
        assert put_text.call_args_list[0].args[1] == "SUSPICIOUS_OBJECT"


# ---------------------------------------------------------------------------
# Người đứng yên / đã có quyền bị người có quyền đi ngang che khuất: không phải bám đuôi
# ---------------------------------------------------------------------------

def test_stationary_person_hidden_by_passing_lead_and_reappearing_does_not_trigger():
    detector = TailgatingDetector()
    still = _box(300, 150, 360, 350)
    lead0 = _box(40, 150, 100, 350)
    found = []
    for i in range(20):
        lb = _shift(lead0, 18.0 * i)
        tracks = [(1, lb)]
        persons = {1: _person(1, lb, code="SE0001", state="AUTHORIZED")}
        if i < 10:
            tracks.append((2, still))
            persons[2] = _person(2, still, state="VERIFYING")
        elif i >= 14:
            # ByteTrack cấp ID mới khi người đứng yên hiện ra lại tại chỗ cũ
            tracks.append((7, still))
            persons[7] = _person(7, still, state="VERIFYING")
        found.extend(_step(detector, tracks, persons, t=100.0 + i * 0.25))
    assert found == []


def test_track_authorized_by_own_face_then_released_is_not_reported_when_hidden():
    detector = TailgatingDetector()
    lead0 = _box(160, 150, 220, 350)
    back0 = _box(130, 150, 190, 350)
    found = []
    for i in range(8):
        lb = _shift(lead0, 18.0 * i)
        tracks = [(1, lb)]
        persons = {1: _person(1, lb, code="SE0001", state="AUTHORIZED")}
        if i < 4:
            bb = _shift(back0, 18.0 * i)
            tracks.append((2, bb))
            # Frame đầu #2 đã khớp mặt có quyền; sau đó danh tính bị gỡ (mặt bị gán nhầm sang track khác)
            persons[2] = _person(2, bb, code="SE0002", state="AUTHORIZED") if i == 0 else _person(2, bb, state="VERIFYING")
        found.extend(_step(detector, tracks, persons, t=100.0 + i * 0.25))
    assert found == []

def test_track_denied_then_given_another_persons_face_is_still_reported_when_hidden():
    # 18/12 CAM-005 #922: người không có quyền bị từ chối bằng mặt, rồi nhận nhầm mặt người có quyền khác (chuyền danh tính)
    # -> không được miễn trà trộn 10s, nấp sau người dẫn rồi mất dấu vẫn là SWALLOWED
    detector = TailgatingDetector()
    lead0 = _box(160, 150, 220, 350)
    back0 = _box(130, 150, 190, 350)
    found = []
    for i in range(8):
        lb = _shift(lead0, 18.0 * i)
        tracks = [(1, lb)]
        persons = {1: _person(1, lb, code="SE0001", state="AUTHORIZED")}
        if i < 5:
            bb = _shift(back0, 18.0 * i)
            tracks.append((2, bb))
            if i == 0:
                persons[2] = _person(2, bb, code="SO0001", state="UNAUTHORIZED", is_authorized=False)
            elif i == 1:
                persons[2] = _person(2, bb, code="SE0002", state="AUTHORIZED")
            else:
                persons[2] = _person(2, bb, state="VERIFYING")
        found.extend(_step(detector, tracks, persons, t=100.0 + i * 0.25))
    assert [s.trigger for s in found] == [TRIGGER_SWALLOWED]
    assert found[0].suspect_track_id == 2


def _peel_warmup(detector, lead0):
    for i in range(4):
        lb = _shift(lead0, 18.0 * i)
        _step(detector, [(1, lb)], {1: _person(1, lb, code="SE0001", state="AUTHORIZED")}, t=100.0 + i * 0.25)


def test_peel_off_track_that_takes_over_the_lead_box_is_not_reported():
    # Người dẫn cúi xuống làm lộ người sau một chút rồi che lại: ByteTrack chuyển id người sau sang khung người dẫn
    # -> không được vẽ / phát TAILGATING lên khung người dẫn
    detector = TailgatingDetector()
    lead0 = _box(120, 150, 180, 350)
    _peel_warmup(detector, lead0)
    lb_birth = _shift(lead0, 18.0 * 4)
    peel_birth = _box(lb_birth.x1 - 20, 150, lb_birth.x2 - 20, 350)
    emitted = []
    persons = {1: _person(1, lb_birth, code="SE0001", state="AUTHORIZED"), 5: _person(5, peel_birth, state="VERIFYING")}
    emitted.extend(_step(detector, [(1, lb_birth), (5, peel_birth)], persons, t=101.0))
    for k in range(1, 8):
        lb = _shift(lead0, 18.0 * (4 + k))
        # #1 không còn: id #5 nằm trên khung của người dẫn
        emitted.extend(_step(detector, [(5, lb)], {5: _person(5, lb, state="VERIFYING")}, t=101.0 + k * 0.25))
    assert emitted == []


def test_peel_off_evidence_is_the_frame_where_the_suspect_was_most_visible():
    detector = TailgatingDetector()
    lead0 = _box(120, 150, 180, 350)
    _peel_warmup(detector, lead0)
    emitted = []
    for k in range(8):
        lb = _shift(lead0, 18.0 * (4 + k))
        # k = 2: người sau lộ hẳn ra (lệch 60px khỏi người dẫn); các frame khác bị che một phần
        offset = 60.0 if k == 2 else 20.0
        pb = _box(lb.x1 - offset, 150, lb.x2 - offset, 350)
        frame = np.full((H, W, 3), 50 + k, dtype=np.uint8)
        persons = {1: _person(1, lb, code="SE0001", state="AUTHORIZED"), 5: _person(5, pb, state="VERIFYING")}
        emitted.extend(_step(detector, [(1, lb), (5, pb)], persons, t=101.0 + k * 0.25, frame=frame))
    assert [s.trigger for s in emitted] == [TRIGGER_PEEL_OFF]
    assert int(emitted[0].snapshot[0, 0, 0]) == 52

def _dash_behind_lead(back_box):
    """Người dẫn có quyền đi đều; người sau chạy tới chỉ kịp hiện 1 frame cạnh người dẫn rồi mất khung."""
    detector = TailgatingDetector()
    lead0 = _box(160, 150, 220, 350)
    found = []
    for i in range(10):
        lb = _shift(lead0, 18.0 * i)
        tracks = [(1, lb)]
        persons = {1: _person(1, lb, code="SE0001", state="AUTHORIZED")}
        if i == 4:
            bb = back_box(lb)
            tracks.append((2, bb))
            persons[2] = _person(2, bb, state="VERIFYING")
        found.extend(_step(detector, tracks, persons, t=100.0 + i * 0.25))
    return found


def test_one_frame_next_to_lead_then_hidden_behind_lead_is_swallowed():
    # 18/12: A chạy nhanh, 2-3 FPS chỉ thấy A sát B 1 frame (bị B che >= 30%) rồi núp kín -> trà trộn, không phải UNKNOWN
    found = _dash_behind_lead(lambda lb: _box(lb.x1 - 25, 140, lb.x2 - 25, 340))
    assert [s.trigger for s in found] == [TRIGGER_SWALLOWED]
    assert found[0].suspect_track_id == 2 and found[0].front_identity_code == "SE0001"


def test_one_frame_next_to_lead_but_barely_covered_is_not_swallowed():
    # Chỉ đứng cạnh (che < 30%) 1 frame rồi mất: chưa đủ bằng chứng núp sau người dẫn -> vẫn để engine chốt mất dấu
    found = _dash_behind_lead(lambda lb: _box(lb.x1 - 55, 140, lb.x2 - 55, 340))
    assert found == []

def test_track_peeling_off_beside_lead_then_leaving_view_is_labelled_peel_off():
    # 18/12 CAM-005 #416: người tách ra cạnh người dẫn 2 frame (không bị che) rồi đi khuất qua cửa -> PEEL_OFF,
    # không phải "nấp kín sau lưng" (SWALLOWED)
    detector = TailgatingDetector()
    lead0 = _box(160, 150, 220, 350)
    found = []
    for i in range(10):
        lb = _shift(lead0, 18.0 * i)
        tracks = [(1, lb)]
        persons = {1: _person(1, lb, code="SE0001", state="AUTHORIZED")}
        if i in (4, 5):
            bb = _box(lb.x1 - 65 - 4 * (i - 4), 150, lb.x1 - 5 - 4 * (i - 4), 345)
            tracks.append((2, bb))
            persons[2] = _person(2, bb, state="VERIFYING")
        found.extend(_step(detector, tracks, persons, t=100.0 + i * 0.25))
    assert [s.trigger for s in found] == [TRIGGER_PEEL_OFF]
    assert found[0].suspect_track_id == 2 and found[0].front_identity_code == "SE0001"

def _lead_verifying_run(lead_result_at, lead_result_state, lead_waiting_state="VERIFYING", frames=40):
    """Người dẫn chưa có quyền đi trước, người sau đi sát 6 frame rồi núp mất; người dẫn có kết quả sau."""
    detector = TailgatingDetector()
    lead0 = _box(160, 150, 220, 350)
    back0 = _box(130, 150, 190, 350)
    found = []
    for i in range(frames):
        t = 100.0 + i * 0.25
        lb = _shift(lead0, 18.0 * i)
        if lead_result_at is not None and t >= lead_result_at:
            lead = _person(1, lb, code="SE0001", state="AUTHORIZED") if lead_result_state == "AUTHORIZED" \
                else _person(1, lb, state=lead_result_state)
        else:
            lead = _person(1, lb, state=lead_waiting_state)
        tracks, persons = [(1, lb)], {1: lead}
        if i < 6:
            bb = _shift(back0, 18.0 * i)
            tracks.append((2, bb))
            persons[2] = _person(2, bb, state="VERIFYING")
        found.extend(_step(detector, tracks, persons, t=t))
    return found


@pytest.mark.parametrize("result_at, state, waiting", [
    (102.5, "AUTHORIZED", "VERIFYING"), (102.5, "AUTHORIZED", "UNKNOWN"), (102.5, "UNKNOWN", "VERIFYING"), (None, None, "VERIFYING"),
], ids=["verifying-then-authorized", "unknown-then-authorized", "verifying-then-unknown", "never-verified"])
def test_no_tailgating_when_the_lead_was_not_authorized_while_the_follower_hid(result_at, state, waiting):
    # 18/12: bỏ "nhớ cặp" -> người dẫn phải AUTHORIZED ngay lúc người sau núp, có quyền muộn cũng không tính
    assert _lead_verifying_run(result_at, state, lead_waiting_state=waiting) == []


def test_duplicate_box_of_the_lead_that_disappears_is_not_swallowed():
    # 18/12 13:38 #306: YOLO tách người dẫn #305 thành 2 khung (khung nửa người trên, IoU 0.73) rồi bỏ khung thừa
    detector = TailgatingDetector()
    lead0 = _box(160, 150, 220, 350)
    found = []
    for i in range(10):
        lb = _shift(lead0, 18.0 * i)
        tracks = [(1, lb)]
        persons = {1: _person(1, lb, code="SE0001", state="AUTHORIZED")}
        if i == 4:
            dup = _box(lb.x1, lb.y1, lb.x2, lb.y1 + 140)
            tracks.append((2, dup))
            persons[2] = _person(2, dup, state="VERIFYING")
        found.extend(_step(detector, tracks, persons, t=100.0 + i * 0.25))
    assert found == []


def test_track_swapped_between_two_authorized_people_stays_exempt():
    # 18/12 13:38 #291: SO001 có quyền rồi bị đổi sang SE194249 (cũng có quyền) khi hai người đi lướt qua nhau
    detector = TailgatingDetector()
    lead0 = _box(160, 150, 220, 350)
    back0 = _box(130, 150, 190, 350)
    found = []
    for i in range(8):
        lb = _shift(lead0, 18.0 * i)
        tracks = [(1, lb)]
        persons = {1: _person(1, lb, code="SE0001", state="AUTHORIZED")}
        if i < 4:
            bb = _shift(back0, 18.0 * i)
            tracks.append((2, bb))
            code = "SE0002" if i == 0 else ("SE0003" if i == 1 else None)
            persons[2] = _person(2, bb, code=code, state="AUTHORIZED" if code else "VERIFYING")
        found.extend(_step(detector, tracks, persons, t=100.0 + i * 0.25))
    assert found == []


def test_follower_reappearing_with_a_denied_face_supersedes_the_swallowed_card():
    # 18/12 13:35: #260 SWALLOWED, hiện lại thành #264 khớp mặt SO001 bị từ chối -> UNAUTH thay thẻ trà trộn
    detector = TailgatingDetector()
    found = _swallow(detector, start=100.0)
    assert [s.trigger for s in found] == [TRIGGER_SWALLOWED]
    event_id = found[0].event_id
    lead = _shift(_box(160, 150, 220, 350), 18.0 * 8)
    back = _box(lead.x1 - 50, 150, lead.x2 - 50, 345)
    denied = _person(3, back, code="SO0001", state="VERIFYING", is_authorized=False)
    persons = {1: _person(1, lead, code="SE0001", state="AUTHORIZED"), 3: denied}
    assert _step(detector, [(1, lead), (3, back)], persons, t=102.0) == []
    assert detector.active_alert_sessions().get(3) == event_id
    res = detector.reconcile_resolutions(persons, {3}, 102.3)
    assert [(r.target_event_id, r.reason, r.track_id) for r in res] == [(event_id, REASON_SUPERSEDED_BY_INCIDENT, 3)]

def test_tailgating_supersedes_the_stranger_card_of_the_same_track_even_if_the_engine_lost_it():
    # 18/12 13:55 #53: UNKNOWN_PERSON rồi 1.2s sau TAILGATING cùng track nhưng thiếu supersedes_session_id -> 2 thẻ
    p = _pipeline()
    p._remember_unknown_sessions([SecurityAlertEvent(camera_code="CAM", event_type="UNKNOWN_PERSON", track_id=2,
                                                     roi_session_id="unk-53")], NOON)
    p.analysis_engine.active_tracks.pop(2, None)
    alert = p._build_tailgating_alert(TailgatingSuspicion(
        trigger=TRIGGER_SWALLOWED, track_ids=[1, 2], suspect_track_id=2, suspect_bbox=HIGH_BACK, started_at=NOON + 1.2,
        duration_seconds=1.2, snapshot=FRAME.copy(), crop=None, front_identity_code="SE0001", occlusion_ratio=0.5,
    ))
    assert alert.supersedes_session_id == "unk-53"
    other = p._build_tailgating_alert(TailgatingSuspicion(
        trigger=TRIGGER_SWALLOWED, track_ids=[1, 3], suspect_track_id=3, suspect_bbox=HIGH_BACK, started_at=NOON + 1.2,
        duration_seconds=1.2, snapshot=FRAME.copy(), crop=None, front_identity_code="SE0001", occlusion_ratio=0.5,
    ))
    assert other.supersedes_session_id is None


def test_person_appearing_beside_the_lead_without_overlap_is_not_peel_off():
    # 18/12 13:34:57 #257: đứng song song bên phải #255 (cách 374px, che 0.00), không chui ra từ sau lưng
    detector = TailgatingDetector()
    lead0 = _box(120, 150, 180, 350)
    _peel_warmup(detector, lead0)
    emitted = []
    for k in range(8):
        lb = _shift(lead0, 18.0 * (4 + k))
        pb = _box(lb.x2 + 20, 150, lb.x2 + 80, 350)
        persons = {1: _person(1, lb, code="SE0001", state="AUTHORIZED"), 5: _person(5, pb, state="UNKNOWN")}
        emitted.extend(_step(detector, [(1, lb), (5, pb)], persons, t=101.0 + k * 0.25))
    assert emitted == []


def test_follower_reappearing_outside_the_roi_then_authorized_inside_closes_the_swallowed_card():
    # 18/12 14:05:29: #10 SWALLOWED, hiện lại thành #11 (SO001 có quyền) nhưng sinh ra ngoài ROI rồi mới bước vào
    detector = TailgatingDetector()
    found = _swallow(detector, start=100.0)
    assert [s.trigger for s in found] == [TRIGGER_SWALLOWED]
    event_id = found[0].event_id
    lead = _shift(_box(160, 150, 220, 350), 18.0 * 8)
    lead_persons = lambda b: _person(1, b, code="SE0001", state="AUTHORIZED")
    outside = _box(lead.x1 - 50, 300, lead.x2 - 50, 470)
    persons = {1: lead_persons(lead), 3: _person(3, outside, code="SO0001", state="NEUTRAL")}
    assert _step(detector, [(1, lead), (3, outside)], persons, t=102.0) == []
    assert detector.active_alert_sessions().get(3) is None
    lead2 = _shift(lead, 18.0)
    inside = _box(lead2.x1 - 50, 270, lead2.x2 - 50, 440)
    persons = {1: lead_persons(lead2), 3: _person(3, inside, code="SO0001", state="AUTHORIZED")}
    assert _step(detector, [(1, lead2), (3, inside)], persons, t=102.25) == []
    assert detector.active_alert_sessions().get(3) == event_id
    res = detector.reconcile_resolutions(persons, set(), 102.3)
    assert [(r.target_event_id, r.reason, r.track_id) for r in res] == [(event_id, REASON_AUTHORIZED_LATE, 3)]


def test_person_appearing_in_front_of_the_lead_is_not_peel_off():
    # 18/12 14:46:56 #168: Minh xuất hiện chồng lên Gia Anh nhưng đứng TRƯỚC (chân thấp hơn, che chân người dẫn)
    detector = TailgatingDetector()
    lead0 = _box(120, 150, 180, 350)
    _peel_warmup(detector, lead0)
    emitted = []
    for k in range(8):
        lb = _shift(lead0, 18.0 * (4 + k))
        lead_cut = _box(lb.x1, lb.y1, lb.x2, 290)  # chân người dẫn bị người đứng trước che
        pb = _box(lb.x1 + 30, 200, lb.x2 + 50, 440)
        persons = {1: _person(1, lead_cut, code="SE0001", state="AUTHORIZED"), 5: _person(5, pb, state="VERIFYING")}
        emitted.extend(_step(detector, [(1, lead_cut), (5, pb)], persons, t=101.0 + k * 0.25))
    assert emitted == []


def test_follower_vanishing_in_front_of_the_lead_is_not_swallowed():
    # Đứng TRƯỚC người dẫn (chân thấp hơn, gần camera) rồi mất khung: người dẫn không thể che khuất người này
    detector = TailgatingDetector()
    lead0 = _box(160, 150, 220, 350)
    back0 = _box(135, 200, 195, 440)
    found = []
    for i in range(8):
        lb = _shift(lead0, 18.0 * i)
        tracks = [(1, lb)]
        persons = {1: _person(1, lb, code="SE0001", state="AUTHORIZED")}
        if i < 4:
            bb = _shift(back0, 18.0 * i)
            tracks.append((2, bb))
            persons[2] = _person(2, bb, state="VERIFYING")
        found.extend(_step(detector, tracks, persons, t=100.0 + i * 0.25))
    assert found == []


# ---------------------------------------------------------------------------
# 20/12/2026: track tạm do ByteTrack đổi id + đường nối trên ảnh bằng chứng
# ---------------------------------------------------------------------------

def test_swallowed_skipped_when_another_track_takes_the_vanished_spot():
    # CAM-0016 15:39 #150: track tạm của chính #148 trong lúc #148 mất khung; #148 hiện lại đúng chỗ #150 biến mất
    detector = TailgatingDetector()
    lead0, back0 = _box(160, 150, 220, 350), _box(130, 150, 190, 350)
    found = []
    for i in range(8):
        lb = _shift(lead0, 18.0 * i)
        tracks = [(1, lb)]
        persons = {1: _person(1, lb, code="SE0001", state="AUTHORIZED")}
        if i < 4:
            bb = _shift(back0, 18.0 * i)
            tracks.append((2, bb))
            persons[2] = _person(2, bb, state="VERIFYING")
        else:
            back_again = _shift(back0, 18.0 * 3 + 4.0 * (i - 3))  # cùng người, id khác, gần như đứng yên tại chỗ
            tracks.append((3, back_again))
            persons[3] = _person(3, back_again, state="VERIFYING")
        found.extend(_step(detector, tracks, persons, t=100.0 + i * 0.25))
    assert [f for f in found if f.trigger == TRIGGER_SWALLOWED and f.suspect_track_id == 2] == []


def test_swallowed_skipped_when_the_original_track_reappears_at_the_vanished_spot():
    # Đúng chuỗi 15:39: #148 (id cũ) mất khung -> #150 (id tạm) sát người dẫn rồi biến mất -> #148 hiện lại đúng chỗ đó
    detector = TailgatingDetector()
    lead0, back0 = _box(160, 150, 220, 350), _box(130, 150, 190, 350)
    found = []
    for i in range(10):
        lb = _shift(lead0, 18.0 * i)
        tracks = [(1, lb)]
        persons = {1: _person(1, lb, code="SE0001", state="AUTHORIZED")}
        bb = _shift(back0, 18.0 * min(i, 5))
        if i < 2 or i >= 6:
            tracks.append((8, bb))
            persons[8] = _person(8, bb, state="VERIFYING")
        elif i < 6:
            tracks.append((9, bb))
            persons[9] = _person(9, bb, state="VERIFYING")
        found.extend(_step(detector, tracks, persons, t=100.0 + i * 0.25))
    assert [f for f in found if f.trigger == TRIGGER_SWALLOWED and f.suspect_track_id == 9] == []


def test_swallowed_suspicion_carries_lead_box_of_the_evidence_frame():
    found = _swallow_with_back(_box(130, 150, 190, 350))
    assert len(found) == 1 and found[0].trigger == TRIGGER_SWALLOWED
    lead_box, suspect_box = found[0].lead_bbox, found[0].suspect_bbox
    assert lead_box is not None
    # Cùng frame chụp: người dẫn luôn đi trước người sau 30px
    assert lead_box.x1 - suspect_box.x1 == pytest.approx(30.0)


def test_peel_off_suspicion_carries_lead_box():
    detector = TailgatingDetector()
    lead0 = _box(120, 150, 180, 350)
    for i in range(4):
        lb = _shift(lead0, 18.0 * i)
        _step(detector, [(1, lb)], {1: _person(1, lb, code="SE0001", state="AUTHORIZED")}, t=100.0 + i * 0.25)
    lb_birth = _shift(lead0, 18.0 * 4)
    peel_birth = _box(lb_birth.x1 - 20, 150, lb_birth.x2 - 20, 350)
    emitted = []
    for k in range(6):
        lb = _shift(lead0, 18.0 * (4 + k))
        pb = _shift(peel_birth, 2.0 * k)
        persons = {1: _person(1, lb, code="SE0001", state="AUTHORIZED"), 5: _person(5, pb, state="VERIFYING")}
        emitted.extend(_step(detector, [(1, lb), (5, pb)], persons, t=101.0 + k * 0.25))
    assert len(emitted) == 1 and emitted[0].trigger == TRIGGER_PEEL_OFF
    assert emitted[0].lead_bbox is not None
    assert emitted[0].lead_bbox.y1 == 150 and emitted[0].lead_bbox.width == pytest.approx(60.0)


def test_evidence_link_is_drawn_between_suspect_and_lead():
    from src.utils.visualizer import FrameVisualizer

    frame = np.zeros((400, 600, 3), dtype=np.uint8)
    out = FrameVisualizer.draw_tailgating_link(frame, _box(100, 100, 160, 300), _box(400, 100, 460, 300), mark_lead=True)
    # Có nét vẽ giữa hai tâm (130,200) -> (430,200) và chấm tròn ở đầu người dẫn
    assert out[195:206, 140:420].any()
    assert out[200, 430].any()
    blank = np.zeros((400, 600, 3), dtype=np.uint8)
    assert FrameVisualizer.draw_tailgating_link(blank, _box(100, 100, 160, 300), None).sum() == 0

