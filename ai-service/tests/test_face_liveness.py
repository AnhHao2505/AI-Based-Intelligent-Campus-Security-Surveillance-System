"""
Chống giả mạo bằng ảnh in (src/core/face_liveness.py) và cách VideoPipeline dùng kết quả.

Chỉ còn MiniFASNet (lớp đo độ màu da đã bỏ): mặt xám không còn bị kết luận ảnh in nếu model không nói vậy.
MiniFASNet: tiền xử lý giữ đúng repo gốc (BGR 0-255, vùng cắt 2.7x / 4.0x, 80x80), điểm = trung bình P(lớp 1).
Pipeline: off không chạy kiểm tra; enforce bỏ kết quả khớp của frame ảnh in, khoá track sau N frame,
gỡ danh tính track đang có khi bị khoá.
"""
from unittest.mock import MagicMock, patch

import numpy as np
import pytest

from src.core import face_liveness as fl
from src.core.entity import BoundingBox, FaceDetectionResult, Point
from src.core.face_liveness import (
    FaceLivenessChecker,
    LivenessResult,
    REASON_FACE_TOO_SMALL,
    REASON_MODEL_LIVE,
    REASON_MODEL_SPOOF,
    REASON_NO_MODEL,
    VERDICT_LIVE,
    VERDICT_SPOOF,
    VERDICT_UNKNOWN,
    create_face_liveness_checker,
    normalize_liveness_mode,
    silent_face_crop_box,
)
from src.pipeline.video_pipeline import VideoPipeline

FACE_BOX = (200.0, 100.0, 300.0, 220.0)  # mặt 100x120 px
SKIN_BGR = (120, 150, 200)               # da sáng: Lab a*,b* dương rõ
GRAY_BGR = (150, 150, 150)


def _colored_scene(h=480, w=640):
    """Cảnh có màu: các mảng màu khác nhau (độ màu trung bình cao)."""
    frame = np.zeros((h, w, 3), dtype=np.uint8)
    frame[:, : w // 3] = (40, 160, 60)
    frame[:, w // 3: 2 * w // 3] = (180, 90, 40)
    frame[:, 2 * w // 3:] = (60, 80, 170)
    return frame


def _paint_face(frame, bgr, box=FACE_BOX):
    x1, y1, x2, y2 = [int(v) for v in box]
    frame[y1:y2, x1:x2] = bgr
    return frame


def _checker(**overrides):
    checker = FaceLivenessChecker(model_paths=[], load_models=False)
    for k, v in overrides.items():
        setattr(checker, k, v)
    return checker


# ---------------------------------------------------------------- không còn lớp màu
def test_grayscale_face_without_model_is_not_judged_spoof():
    frame = _paint_face(_colored_scene(), GRAY_BGR)
    res = _checker().check(frame, FACE_BOX)
    assert (res.verdict, res.reason) == (VERDICT_UNKNOWN, REASON_NO_MODEL)


# ---------------------------------------------------------------- MiniFASNet
def test_crop_box_matches_silent_face_reference():
    # Giữa ảnh: phóng 2.7 lần quanh tâm
    assert silent_face_crop_box(640, 480, (300, 200, 40, 40), 2.7) == (266, 166, 374, 274)
    # Sát mép trái/trên: dịch vào trong ảnh, giữ kích thước
    assert silent_face_crop_box(640, 480, (0, 0, 40, 40), 4.0) == (0, 0, 160, 160)
    # Scale bị giới hạn bởi kích thước ảnh
    lx, ly, rx, ry = silent_face_crop_box(200, 100, (50, 25, 50, 50), 4.0)
    assert (ry - ly) <= 99 and (rx - lx) <= 199


class _FakeSession:
    def __init__(self, logits):
        self.logits = np.asarray(logits, dtype=np.float32).reshape(1, -1)
        self.inputs = []

    def run(self, _outputs, feed):
        self.inputs.append(next(iter(feed.values())))
        return [self.logits]


def _with_models(checker, logits_a, logits_b):
    a, b = _FakeSession(logits_a), _FakeSession(logits_b)
    checker._models = [(a, "input", 2.7), (b, "input", 4.0)]
    return a, b


def test_model_input_is_bgr_0_255_80x80_and_score_is_mean_class1():
    frame = _paint_face(_colored_scene(), SKIN_BGR)
    checker = _checker()
    a, b = _with_models(checker, [0.0, 4.0, 0.0], [0.0, 0.0, 4.0])
    score = checker.model_live_score(frame, FACE_BOX)
    blob = a.inputs[0]
    assert blob.shape == (1, 3, 80, 80) and blob.dtype == np.float32
    assert blob.max() > 1.0  # không chuẩn hoá về 0-1
    # Kênh 0 là B (ảnh BGR giữ nguyên thứ tự)
    assert blob[0, 0, 40, 40] == pytest.approx(SKIN_BGR[0])
    p1 = np.exp(4.0) / (np.exp(4.0) + 2.0)
    p2 = 1.0 / (np.exp(4.0) + 2.0)
    assert score == pytest.approx((p1 + p2) / 2.0, rel=1e-5)


def test_model_verdicts_and_min_face_size():
    frame = _paint_face(_colored_scene(), SKIN_BGR)
    checker = _checker(model_min_face_px=64)  # không phụ thuộc FACE_LIVENESS_MODEL_MIN_FACE_PX trong .env
    _with_models(checker, [0.0, 5.0, 0.0], [0.0, 5.0, 0.0])
    res = checker.check(frame, FACE_BOX)
    assert (res.verdict, res.reason) == (VERDICT_LIVE, REASON_MODEL_LIVE)

    _with_models(checker, [5.0, 0.0, 0.0], [0.0, 0.0, 5.0])
    res = checker.check(frame, FACE_BOX)
    assert (res.verdict, res.reason) == (VERDICT_SPOOF, REASON_MODEL_SPOOF)

    small = (200.0, 100.0, 250.0, 150.0)  # 50 px < 64 px
    res = checker.check(_paint_face(_colored_scene(), SKIN_BGR, small), small)
    assert (res.verdict, res.reason) == (VERDICT_UNKNOWN, REASON_FACE_TOO_SMALL)


def test_grayscale_face_is_judged_by_model_only():
    # Trước đây lớp màu chặn trước và kết luận ảnh in, model không được chạy (CAM-005: người thật bị khoá SPOOF)
    frame = _paint_face(_colored_scene(), GRAY_BGR)
    checker = _checker()
    a, _ = _with_models(checker, [0.0, 9.0, 0.0], [0.0, 9.0, 0.0])
    res = checker.check(frame, FACE_BOX)
    assert (res.verdict, res.reason) == (VERDICT_LIVE, REASON_MODEL_LIVE)
    assert len(a.inputs) == 1


def test_missing_model_files_leave_checker_without_model(tmp_path):
    checker = FaceLivenessChecker(model_paths=[(str(tmp_path / "missing.onnx"), 2.7)])
    assert checker.model_ready is False


def test_mode_parsing_and_off_creates_nothing():
    assert normalize_liveness_mode(" Enforce ") == "enforce"
    assert normalize_liveness_mode("shadow") == "off"
    assert normalize_liveness_mode("bogus") == "off"
    assert normalize_liveness_mode(None) == "off"
    with patch.object(fl.settings, "FACE_LIVENESS_MODE", "off"):
        assert create_face_liveness_checker() is None


# ---------------------------------------------------------------- pipeline
PATCHES = (
    "src.pipeline.video_pipeline.HumanDetector",
    "src.pipeline.video_pipeline.FaceDetector",
    "src.pipeline.video_pipeline.FaceMatcher",
    "src.pipeline.video_pipeline.StorageService",
    "src.pipeline.video_pipeline.get_security_mqtt_client",
    "src.pipeline.video_pipeline.create_face_liveness_checker",
)
FRAME = np.full((600, 800, 3), 120, dtype=np.uint8)
PERSON = BoundingBox(100.0, 130.0, 300.0, 550.0)
FACE = BoundingBox(170.0, 140.0, 250.0, 230.0)


def _with_patches(test):
    for target in PATCHES:
        test = patch(target)(test)
    return test


def _result(verdict):
    reason = {VERDICT_SPOOF: REASON_MODEL_SPOOF, VERDICT_LIVE: REASON_MODEL_LIVE}.get(verdict, REASON_NO_MODEL)
    return LivenessResult(verdict, reason)


def _make_pipeline(mode, verdicts, match_score=0.90):
    pipeline = VideoPipeline(camera_code="CAM-LIVENESS-TEST", enable_motion_gating=False)
    pipeline.roi_polygon = [Point(0, 0), Point(800, 0), Point(800, 600), Point(0, 600)]
    m = pipeline.face_matcher
    m.get_cached_access.return_value = None
    m.get_camera_area_name.return_value = "Khu vực test"
    m.is_camera_public.return_value = False
    m.check_camera_access.return_value = (True, "Hợp lệ", "Khu vực test", "ACCESS_LEVEL")
    m.match_face.return_value = ("USER_GA", "Phan Gia Anh", match_score, True, "NORMAL_USER")
    m.last_best_score = match_score
    pipeline.human_detector.detect_and_track.return_value = [(1, PERSON)]
    pipeline.face_detector.detect_best_face_in_crop.side_effect = lambda *a, **k: FaceDetectionResult(bbox=FACE, score=0.9)
    pipeline._is_face_blurry = lambda _crop: False
    checker = MagicMock()
    checker.check.side_effect = [_result(v) for v in verdicts]
    pipeline.face_liveness = checker
    pipeline.face_liveness_mode = mode
    return pipeline


def _code(pipeline):
    p = pipeline.analysis_engine.active_tracks.get(1)
    return p.face_info.matched_code if p and p.face_info else None


@_with_patches
def test_off_mode_never_changes_recognition(*_mocks):
    pipeline = _make_pipeline("off", [VERDICT_SPOOF] * 5)
    pipeline.process_frame(FRAME, current_time=0.0)
    assert _code(pipeline) == "USER_GA"
    assert pipeline.face_liveness.check.call_count == 0


@_with_patches
def test_enforce_drops_spoof_frames_and_locks_track(*_mocks):
    # 2 frame ảnh in -> khoá; frame sau dù LIVE vẫn không nhận danh tính, và không chạy kiểm tra nữa
    pipeline = _make_pipeline("enforce", [VERDICT_SPOOF, VERDICT_SPOOF, VERDICT_LIVE])
    for t in (0.0, 0.1, 0.2):
        pipeline.process_frame(FRAME, current_time=t)
    assert _code(pipeline) is None
    assert pipeline._tracks[1].liveness["flagged"] is True
    assert pipeline.face_liveness.check.call_count == 2
    assert pipeline._tracks[1].stats["drop_spoof"] == 3
    assert pipeline._tracks[1].stats["drop_low_score"] == 0


@_with_patches
def test_enforce_accepts_live_and_unknown_verdicts(*_mocks):
    pipeline = _make_pipeline("enforce", [VERDICT_UNKNOWN])
    pipeline.process_frame(FRAME, current_time=0.0)
    assert _code(pipeline) == "USER_GA"

    pipeline = _make_pipeline("enforce", [VERDICT_LIVE])
    pipeline.process_frame(FRAME, current_time=0.0)
    assert _code(pipeline) == "USER_GA"


@_with_patches
def test_enforce_single_spoof_frame_does_not_lock_track(*_mocks):
    pipeline = _make_pipeline("enforce", [VERDICT_SPOOF, VERDICT_LIVE])
    pipeline.process_frame(FRAME, current_time=0.0)
    assert _code(pipeline) is None
    pipeline.process_frame(FRAME, current_time=0.1)
    assert _code(pipeline) == "USER_GA"
    assert pipeline._tracks[1].liveness["flagged"] is False


@_with_patches
def test_enforce_spoof_frames_must_be_consecutive(*_mocks):
    # Điểm mặt thật dao động: SPOOF xen kẽ LIVE không được cộng dồn tới mức khoá track
    pipeline = _make_pipeline("enforce", [VERDICT_SPOOF, VERDICT_LIVE] * 4)
    for i in range(8):
        pipeline.process_frame(FRAME, current_time=i * 0.1)
    assert pipeline._tracks[1].liveness["flagged"] is False
    assert pipeline._tracks[1].liveness["spoof"] <= 1
    assert _code(pipeline) == "USER_GA"


@_with_patches
def test_enforce_revokes_identity_when_reverify_finds_print(*_mocks):
    # Điểm khớp 0.60 < FACE_REVERIFY_SCORE_THRESHOLD -> track được quét lại sau mỗi 3 s
    pipeline = _make_pipeline("enforce", [VERDICT_UNKNOWN, VERDICT_SPOOF, VERDICT_SPOOF], match_score=0.60)
    pipeline.process_frame(FRAME, current_time=0.0)
    assert _code(pipeline) == "USER_GA"
    pipeline.process_frame(FRAME, current_time=3.5)
    assert _code(pipeline) == "USER_GA"  # 1 frame ảnh in: chưa khoá, giữ danh tính
    pipeline.process_frame(FRAME, current_time=7.0)
    assert _code(pipeline) is None
    assert pipeline.analysis_engine.active_tracks[1].security_display_state != "AUTHORIZED"


@_with_patches
def test_unmatched_small_face_skips_liveness_check(*_mocks):
    from src.config import settings
    pipeline = _make_pipeline("enforce", [VERDICT_SPOOF])
    pipeline.face_matcher.match_face.return_value = None
    pipeline.face_matcher.last_best_score = 0.1
    small_face = BoundingBox(170.0, 140.0, 210.0, 180.0)  # 40x40 < 64px
    pipeline.face_detector.detect_best_face_in_crop.side_effect = lambda *a, **k: FaceDetectionResult(bbox=small_face, score=0.9)
    with patch.object(settings, "FACE_LIVENESS_MODEL_MIN_FACE_PX", 64):
        pipeline.process_frame(FRAME, current_time=0.0)
    assert pipeline.face_liveness.check.call_count == 0


@_with_patches
def test_liveness_state_is_cleaned_when_track_disappears(*_mocks):
    pipeline = _make_pipeline("enforce", [VERDICT_SPOOF])
    pipeline.process_frame(FRAME, current_time=0.0)
    assert pipeline._tracks[1].liveness is not None
    pipeline.human_detector.detect_and_track.return_value = []
    for t in (1.0, 5.0, 10.0, 20.0):
        pipeline.process_frame(FRAME, current_time=t)
    assert 1 not in pipeline._tracks


# ---------------------------------------------------------------------------
# Hiển thị kết quả liveness lên khung hình (luồng live-annotated, video sự cố)
# ---------------------------------------------------------------------------

@_with_patches
def test_liveness_result_is_marked_on_tracked_person(*_mocks):
    pipeline = _make_pipeline("enforce", [VERDICT_SPOOF, VERDICT_SPOOF])
    pipeline.process_frame(FRAME, current_time=0.0)
    person = pipeline.analysis_engine.active_tracks[1]
    assert person.liveness_verdict == VERDICT_SPOOF
    assert person.liveness_flagged is False
    assert person.liveness_spoof_code == "USER_GA"
    pipeline.process_frame(FRAME, current_time=0.1)
    assert pipeline.analysis_engine.active_tracks[1].liveness_flagged is True


@_with_patches
def test_unknown_verdict_does_not_overwrite_last_live_verdict(*_mocks):
    # Điểm khớp 0.60 -> quét lại sau 3 s; lần quét lại mặt quá nhỏ (UNKNOWN) không xoá nhãn "người thật"
    pipeline = _make_pipeline("enforce", [VERDICT_LIVE, VERDICT_UNKNOWN], match_score=0.60)
    pipeline.process_frame(FRAME, current_time=0.0)
    pipeline.process_frame(FRAME, current_time=3.5)
    assert pipeline.face_liveness.check.call_count == 2
    assert pipeline.analysis_engine.active_tracks[1].liveness_verdict == VERDICT_LIVE


def _drawn_label(person):
    from src.utils.visualizer import FrameVisualizer
    with patch("src.utils.visualizer.cv2.putText") as put_text:
        FrameVisualizer.draw_tracked_persons(np.zeros((600, 800, 3), dtype=np.uint8), [person])
    return put_text.call_args[0][1]


def _person(state, matched_code=None, authorized=False, **liveness):
    from src.core.entity import TrackedPerson
    face = FaceDetectionResult(bbox=FACE, score=0.9, matched_code=matched_code,
                               matched_name="Phan Gia Anh" if matched_code else None, is_authorized=authorized)
    p = TrackedPerson(track_id=7, bbox=PERSON, face_detected=True, face_info=face, is_in_roi=True)
    p.security_display_state = state
    for k, v in liveness.items():
        setattr(p, f"liveness_{k}", v)
    return p


def test_overlay_label_shows_liveness():
    assert _drawn_label(_person("AUTHORIZED", "USER_GA", True, verdict=VERDICT_LIVE)) == "#7 Phan Gia Anh"
    # 1 frame ảnh in lẻ (chưa khoá track): không vẽ SPOOF, tránh nhãn nhảy qua lại
    assert _drawn_label(_person("UNKNOWN", verdict=VERDICT_SPOOF, spoof_code="USER_GA")) == "#7 UNKNOWN"
    assert _drawn_label(_person("UNKNOWN", verdict=VERDICT_SPOOF, flagged=True, spoof_code="USER_GA")) == "#7 SPOOF"
    # Mặt thật: không thêm chữ (khung xanh đã đủ); chưa đo liveness cũng vậy
    assert _drawn_label(_person("AUTHORIZED", "USER_GA", True)) == "#7 Phan Gia Anh"


def test_flagged_print_is_drawn_even_outside_roi():
    from src.utils.visualizer import FrameVisualizer
    p = _person("NEUTRAL", verdict=VERDICT_SPOOF, flagged=True, spoof_code="USER_GA")
    p.is_in_roi = False
    with patch("src.utils.visualizer.cv2.putText") as put_text:
        FrameVisualizer.draw_tracked_persons(np.zeros((600, 800, 3), dtype=np.uint8), [p], only_in_roi=True)
    assert put_text.call_args[0][1] == "#7 SPOOF"


# ---------------------------------------------------------------------------
# Chờ xác minh: mặt khớp nhưng quá nhỏ để kiểm tra người thật (enforce)
# ---------------------------------------------------------------------------

SMALL = LivenessResult(VERDICT_UNKNOWN, REASON_FACE_TOO_SMALL)
LIVE = LivenessResult(VERDICT_LIVE, REASON_MODEL_LIVE)


def _set_verdicts(pipeline, results):
    pipeline.face_liveness.check.side_effect = list(results)


@_with_patches
def test_small_face_waits_for_verification_then_live_grants_identity(*_mocks):
    pipeline = _make_pipeline("enforce", [])
    _set_verdicts(pipeline, [SMALL, SMALL, LIVE])
    pipeline.process_frame(FRAME, current_time=0.0)
    person = pipeline.analysis_engine.active_tracks[1]
    assert _code(pipeline) is None
    assert person.liveness_pending_since == 0.0 and person.liveness_pending_code == "USER_GA"
    assert pipeline._tracks[1].stats["drop_liveness_pending"] == 1

    pipeline.process_frame(FRAME, current_time=3.0)  # sau thời gian đệm nhưng còn trong giờ chờ
    person = pipeline.analysis_engine.active_tracks[1]
    assert _code(pipeline) is None
    assert person.security_display_state == "VERIFYING"
    assert not person.alert_unknown_sent

    pipeline.process_frame(FRAME, current_time=4.0)  # tiến lại gần -> LIVE
    person = pipeline.analysis_engine.active_tracks[1]
    assert _code(pipeline) == "USER_GA"
    assert person.liveness_pending_since is None
    assert person.liveness_verdict == VERDICT_LIVE


@_with_patches
def test_small_face_pending_times_out_to_unknown(*_mocks):
    pipeline = _make_pipeline("enforce", [])
    pipeline.face_liveness.check.side_effect = None
    pipeline.face_liveness.check.return_value = SMALL
    from src.config import settings
    with patch.object(settings, "FACE_LIVENESS_PENDING_MAX_SECONDS", 6.0):  # không phụ thuộc .env
        for i in range(0, 21):
            pipeline.process_frame(FRAME, current_time=i * 0.5)  # 0 .. 10 s, quá 1.5 s đệm + 6 s chờ
    person = pipeline.analysis_engine.active_tracks[1]
    assert _code(pipeline) is None
    assert person.security_display_state == "UNKNOWN"
    assert person.alert_unknown_sent


@_with_patches
def test_small_face_on_reverify_keeps_live_verified_identity(*_mocks):
    # Điểm khớp 0.60 -> quét lại sau 3 s; đã qua LIVE thì mặt nhỏ lúc quét lại không làm mất danh tính
    pipeline = _make_pipeline("enforce", [], match_score=0.60)
    _set_verdicts(pipeline, [LIVE, SMALL, SMALL])
    for t in (0.0, 3.5, 7.0):
        pipeline.process_frame(FRAME, current_time=t)
        assert _code(pipeline) == "USER_GA"
    assert pipeline.analysis_engine.active_tracks[1].liveness_pending_since is None


@_with_patches
def test_small_face_does_not_block_in_off_mode(*_mocks):
    pipeline = _make_pipeline("off", [])
    _set_verdicts(pipeline, [SMALL])
    pipeline.process_frame(FRAME, current_time=0.0)
    assert _code(pipeline) == "USER_GA"


@_with_patches
def test_pending_can_be_disabled(*_mocks):
    pipeline = _make_pipeline("enforce", [])
    _set_verdicts(pipeline, [SMALL])
    from src.config import settings
    with patch.object(settings, "FACE_LIVENESS_PENDING_MAX_SECONDS", 0.0):
        pipeline.process_frame(FRAME, current_time=0.0)
    assert _code(pipeline) == "USER_GA"


def test_overlay_label_for_pending_verification():
    p = _person("VERIFYING", pending_since=1.0, pending_code="USER_GA")
    assert _drawn_label(p) == "#7 SPOOF_CHECKING"
    p = _person("UNKNOWN", pending_since=1.0, pending_code="USER_GA")
    assert _drawn_label(p) == "#7 UNKNOWN"


@_with_patches
def test_enforce_spoof_emits_face_spoof_event_even_in_public_area(*_mocks):
    from src.pipeline.detection_settings import DetectionSettings
    pipeline = _make_pipeline("enforce", [VERDICT_SPOOF, VERDICT_SPOOF, VERDICT_SPOOF])
    pipeline.face_matcher.is_camera_public.return_value = True
    pipeline.apply_detection_settings(
        DetectionSettings(
            day_enabled=True,
            night_enabled=True,
            unknown_alert_enabled=False,
            liveness_mode="enforce",
            area_public=True,
        )
    )
    all_alerts = []
    for t in (0.0, 0.4, 0.8):
        _, _, alerts = pipeline.process_frame(FRAME, current_time=t)
        all_alerts.extend(alerts)
    spoof_alerts = [a for a in all_alerts if a.event_type == "FACE_SPOOF"]
    assert len(spoof_alerts) >= 1
    assert spoof_alerts[0].details.startswith("[FACE_SPOOF] Vị trí:")
    assert "Lý do" not in spoof_alerts[0].details
    assert pipeline.analysis_engine.active_tracks[1].security_display_state == "SPOOF"
    assert all(a.event_type != "UNKNOWN_PERSON" for a in all_alerts)


@_with_patches
def test_unknown_far_then_spoof_close_emits_face_spoof_with_supersedes_and_no_30s_block(*_mocks):
    from src.config import settings
    pipeline = _make_pipeline("enforce", [])
    pipeline.face_liveness.check.side_effect = None
    pipeline.face_liveness.check.return_value = SMALL
    unknown_session = None
    with patch.object(settings, "FACE_LIVENESS_PENDING_MAX_SECONDS", 3.0):
        for i in range(0, 15):  # 0.0 .. 7.0s
            _, _, step_alerts = pipeline.process_frame(FRAME, current_time=i * 0.5)
            for a in step_alerts:
                if a.event_type == "UNKNOWN_PERSON":
                    unknown_session = a.roi_session_id
        assert unknown_session is not None

        # Bước lại gần trong cooldown 30s -> 2 frame ảnh in -> phải bắn FACE_SPOOF ngay lập tức
        pipeline.face_liveness.check.return_value = _result(VERDICT_SPOOF)
        spoof_alerts = []
        for t in (7.5, 7.8):
            _, _, step_alerts = pipeline.process_frame(FRAME, current_time=t)
            spoof_alerts.extend([a for a in step_alerts if a.event_type == "FACE_SPOOF"])
        assert len(spoof_alerts) == 1
        assert spoof_alerts[0].supersedes_session_id == unknown_session

        # Frame tiếp theo vẫn SPOOF -> không bắn lặp FACE_SPOOF lần 2
        _, _, extra = pipeline.process_frame(FRAME, current_time=8.2)
        assert [a for a in extra if a.event_type == "FACE_SPOOF"] == []


@_with_patches
def test_unmatched_face_skips_liveness_and_is_reported_as_unknown(*_mocks):
    """Liveness chỉ chặn ảnh in để được cấp quyền: mặt chưa khớp ai không chạy liveness, vẫn bị báo người lạ như thường."""
    from src.config import settings
    pipeline = _make_pipeline("enforce", [VERDICT_SPOOF] * 20)
    pipeline.face_matcher.match_face.return_value = None
    large_face = BoundingBox(150.0, 120.0, 230.0, 210.0)  # 80x90 >= 64px
    pipeline.face_detector.detect_best_face_in_crop.side_effect = lambda *a, **k: FaceDetectionResult(bbox=large_face, score=0.9)
    alerts = []
    with patch.object(settings, "FACE_LIVENESS_MODEL_MIN_FACE_PX", 64):
        for i in range(0, 12):
            _, _, step_alerts = pipeline.process_frame(FRAME, current_time=i * 0.3)
            alerts.extend(step_alerts)
    assert pipeline.face_liveness.check.call_count == 0
    assert [a for a in alerts if a.event_type == "FACE_SPOOF"] == []
    assert [a.event_type for a in alerts if a.event_type == "UNKNOWN_PERSON"] == ["UNKNOWN_PERSON"]


@_with_patches
def test_matched_but_known_unauthorized_skips_liveness_and_reports_unauthorized(*_mocks):
    """Dùng ảnh của người ĐÃ BIẾT là không có quyền: không chạy liveness, vẫn báo UNAUTHORIZED_PERSON như thường."""
    pipeline = _make_pipeline("enforce", [VERDICT_SPOOF] * 20)
    denied = (False, "Cấp độ không đủ", "Khu vực test", "ACCESS_LEVEL", None)
    pipeline.face_matcher.get_cached_access.return_value = denied
    pipeline.face_matcher.check_camera_access.return_value = denied
    alerts = []
    for i in range(0, 14):
        _, _, step_alerts = pipeline.process_frame(FRAME, current_time=i * 0.3)
        alerts.extend(step_alerts)
    assert pipeline.face_liveness.check.call_count == 0
    kinds = {a.event_type for a in alerts}
    assert "FACE_SPOOF" not in kinds
    assert "UNAUTHORIZED_PERSON" in kinds


@_with_patches
def test_matched_with_unknown_access_still_runs_liveness(*_mocks):
    """Chưa biết quyền (chưa có quyết định) -> vẫn chạy liveness, để ảnh in của người có quyền không được cấp quyền."""
    pipeline = _make_pipeline("enforce", [VERDICT_SPOOF] * 5)
    for t in (0.0, 0.3, 0.6):
        pipeline.process_frame(FRAME, current_time=t)
    assert pipeline.face_liveness.check.call_count >= 1

@_with_patches
def test_inherited_unknown_verdict_does_not_swallow_face_spoof(*_mocks):
    """
    CAM-005 16/12 (#1495 -> #1518): track cũ đã bắn UNKNOWN_PERSON; ByteTrack đổi id, track mới kế thừa cảnh báo
    người lạ còn trong 30 s. Track mới bị khoá ảnh in (2 frame SPOOF) thì vẫn phải bắn FACE_SPOOF, thay thế tại chỗ
    phiên UNKNOWN cũ. Trước đây ngoại lệ nâng cấp chỉ mở khi chính lượt vào ROI của track đó đã bắn người lạ.
    """
    pipeline = _make_pipeline("enforce", [])
    pipeline.face_matcher.match_face.return_value = None
    pipeline.face_matcher.last_best_score = 0.1
    pipeline.face_liveness.check.side_effect = None
    pipeline.face_liveness.check.return_value = _result(VERDICT_LIVE)

    unknown_session = None
    t = 0.0
    while t < 4.0:
        _, _, step = pipeline.process_frame(FRAME, current_time=t)
        for a in step:
            if a.event_type == "UNKNOWN_PERSON":
                unknown_session = a.roi_session_id
        t = round(t + 0.2, 2)
    assert unknown_session is not None

    # Đổi id tại chỗ: track 1 mất, track 2 xuất hiện đúng vị trí đó
    pipeline.human_detector.detect_and_track.return_value = [(2, PERSON)]
    _, _, step = pipeline.process_frame(FRAME, current_time=4.2)
    assert [a for a in step if a.event_type == "UNKNOWN_PERSON"] == []
    p2 = pipeline.analysis_engine.active_tracks[2]
    assert p2.alert_unknown_sent is True  # kế thừa cảnh báo người lạ của track 1

    # Người ở track 2 giơ ảnh in của một người có quyền (liveness chỉ chạy khi mặt khớp) -> 2 frame SPOOF -> khoá
    pipeline.face_matcher.match_face.return_value = ("USER_GA", "Phan Gia Anh", 0.90, True, "NORMAL_USER")
    pipeline.face_liveness.check.return_value = _result(VERDICT_SPOOF)
    spoof = []
    for t in (4.4, 4.6, 4.8, 5.0):
        _, _, step = pipeline.process_frame(FRAME, current_time=t)
        spoof.extend(a for a in step if a.event_type == "FACE_SPOOF")
    assert len(spoof) == 1
    assert spoof[0].track_id == 2
    assert spoof[0].supersedes_session_id == unknown_session
    assert p2.security_display_state == "SPOOF"
