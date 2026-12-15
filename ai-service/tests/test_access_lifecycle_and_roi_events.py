"""
Unit tests for G4.1, G4.2, and G4.3:
- G4.1: Cache HIT on access check must NOT mark roi_entry_logged = True prematurely,
        allowing frame_analysis_engine to generate ENTRY roi_access_events for Backend.
- G4.2: Identity switch (A -> B) does NOT send redundant EXIT(A) call (since Backend dropped EXIT logging).
- G4.3: process_single_frame (/analyze-frame) does NOT query Backend for "UNKNOWN", avoiding redundant HTTP calls.
"""
from contextlib import ExitStack
from threading import Event, Lock
from unittest.mock import MagicMock, Mock, patch

import numpy as np
import pytest

from src.config import settings
from src.core.entity import BoundingBox, FaceDetectionResult, Point, SecurityAlertEvent
from src.core.face_matcher import AccessCheckResult, FaceMatcher
from src.pipeline.detection_settings import parse_detection_settings
from src.pipeline.video_pipeline import VideoPipeline

PATCHES = (
    "src.pipeline.video_pipeline.HumanDetector",
    "src.pipeline.video_pipeline.FaceDetector",
    "src.pipeline.video_pipeline.FaceMatcher",
    "src.pipeline.video_pipeline.StorageService",
    "src.pipeline.video_pipeline.get_security_mqtt_client",
)


def _with_patches(test):
    for target in PATCHES:
        test = patch(target)(test)
    return test


def _make_pipeline():
    pipeline = VideoPipeline(camera_code="CAM-G4-TEST", enable_motion_gating=False)
    # ROI ở nửa dưới khung hình: [0, 300] -> [800, 600]
    pipeline.roi_polygon = [Point(0, 300), Point(800, 300), Point(800, 600), Point(0, 600)]
    pipeline.set_roi_polygon(pipeline.roi_polygon)

    m = pipeline.face_matcher
    m.get_cached_access.return_value = None
    m.get_camera_area_name.return_value = "Khu vực kiểm thử G4"
    m.is_camera_public.return_value = False
    m.check_camera_access.return_value = (True, "Hợp lệ", "Khu vực kiểm thử G4", "ACCESS_LEVEL", None)
    return pipeline


FRAME = np.full((600, 800, 3), 120, dtype=np.uint8)


@_with_patches
def test_g4_1_cache_hit_does_not_suppress_roi_entry_event(*_mocks):
    """
    G4.1: Khi người được nhận diện ngoài ROI hoặc khi Cache HIT,
    hệ thống không được đánh dấu trước `roi_entry_logged = True`.
    Khi người đó bước chân vào ROI, engine phải tạo ra sự kiện `ENTRY` trong `roi_access_events`.
    """
    pipeline = _make_pipeline()
    # Giả lập cached access cho "USER_A"
    pipeline.face_matcher.get_cached_access.return_value = (
        True, "Được phép vào khu vực", "Khu vực kiểm thử G4", "STUDENT", None
    )

    # 1. Tạo Track 1 ở ngoài ROI (nửa trên khung hình: y: 50..200)
    outside_box = BoundingBox(100.0, 50.0, 200.0, 200.0) # bottom_center y = 200 < 300
    pipeline.human_detector.detect_and_track.return_value = [(1, outside_box)]
    pipeline.face_detector.detect_best_face_in_crop.return_value = FaceDetectionResult(
        bbox=BoundingBox(120.0, 60.0, 180.0, 120.0), score=0.95
    )
    pipeline.face_matcher.match_face.return_value = ("USER_A", "Nguyen Van A", 0.90, True, "STUDENT")

    # Xử lý frame ở ngoài ROI
    pipeline.process_frame(FRAME, current_time=1.0)
    p = pipeline.analysis_engine.active_tracks.get(1)
    assert p is not None
    assert p.face_info.matched_code == "USER_A"
    # G4.1: Phải đảm bảo chưa bị đánh dấu roi_entry_logged = True
    assert getattr(p, "roi_entry_logged", False) is False, "roi_entry_logged không được bật khi người đang ngoài ROI!"

    # 2. Người bước vào trong ROI (nửa dưới khung hình: y: 350..550)
    inside_box = BoundingBox(100.0, 350.0, 200.0, 550.0) # bottom_center y = 550 > 300
    pipeline.human_detector.detect_and_track.return_value = [(1, inside_box)]
    pipeline.face_detector.detect_best_face_in_crop.return_value = None # Không cần quét lại mặt vì score=0.90

    # Chạy process_frame khi đã ở trong ROI
    _, _, roi_events = pipeline.analysis_engine.process_frame(
        detected_tracks=[(1, inside_box)],
        roi_polygons=pipeline.roi_polygons,
        frame_size=(800, 600),
        camera_code=pipeline.camera_code,
        current_time=2.0
    )

    # Đảm bảo sinh ra sự kiện ENTRY cho USER_A
    assert len(roi_events) == 1, f"Kỳ vọng 1 sự kiện ENTRY nhưng nhận: {roi_events}"
    assert roi_events[0]["user_code"] == "USER_A"
    assert roi_events[0]["direction"] == "ENTRY"


@_with_patches
def test_g4_2_identity_switch_does_not_call_exit(*_mocks):
    """
    G4.2: Khi đổi danh tính từ USER_A sang USER_B trong ROI,
    hệ thống chỉ gửi ENTRY(USER_B), KHÔNG gửi EXIT(USER_A) vì Backend đã bỏ chức năng ghi nhận EXIT.
    """
    pipeline = _make_pipeline()
    matcher = pipeline.face_matcher

    # Gọi trực tiếp _handle_identity_switch
    pipeline._handle_identity_switch(
        track_id=1,
        old_code="USER_A",
        new_code="USER_B",
        roi_label="Cổng chính",
        need_entry=True
    )

    # Kiểm tra các lệnh gọi tới check_camera_access
    calls = matcher.check_camera_access.call_args_list
    assert len(calls) == 1, f"Kỳ vọng đúng 1 cuộc gọi (ENTRY), nhưng nhận {len(calls)} calls: {calls}"

    _, kwargs = calls[0]
    # Cuộc gọi phải là ENTRY cho USER_B
    args = calls[0].args
    called_code = args[1] if len(args) > 1 else kwargs.get("user_code")
    direction = kwargs.get("event_direction")

    assert called_code == "USER_B", f"Kỳ vọng ghi ENTRY cho USER_B, nhận {called_code}"
    assert direction == "ENTRY", f"Kỳ vọng direction ENTRY, nhận {direction}"

    # Đảm bảo không có cuộc gọi nào mang EXIT
    for call in calls:
        assert call.kwargs.get("event_direction") != "EXIT", "Lỗi G4.2: Vẫn còn gọi check_camera_access với EXIT!"


@_with_patches
def test_g4_3_process_single_frame_unknown_does_not_call_backend(*_mocks):
    """
    G4.3: Trong process_single_frame (/analyze-frame), khi phát hiện khuôn mặt người lạ (không khớp trong CSDL),
    hệ thống tự gán trạng thái người lạ mà KHÔNG gọi HTTP tới Backend check_camera_access("UNKNOWN").
    """
    pipeline = _make_pipeline()
    matcher = pipeline.face_matcher
    matcher.check_camera_access.reset_mock()

    # Giả lập: Human detector tìm thấy 1 người
    boxes = [(1, BoundingBox(100.0, 100.0, 300.0, 500.0))]
    pipeline.human_detector.detect.return_value = boxes
    pipeline.human_detector.detect_and_track.return_value = boxes
    # Face detector tìm thấy mặt
    pipeline.face_detector.detect_best_face_in_crop.return_value = FaceDetectionResult(
        bbox=BoundingBox(120.0, 110.0, 220.0, 210.0), score=0.90
    )
    # Face matcher KHÔNG khớp với ai trong CSDL (trả None)
    matcher.match_face.return_value = None

    annotated, persons, alerts = pipeline.process_single_frame(FRAME, current_time=1.0)

    # Kiểm tra rằng KHÔNG có cuộc gọi check_camera_access("UNKNOWN") nào tới Backend
    for call in matcher.check_camera_access.call_args_list:
        args = call.args
        kwargs = call.kwargs
        code = args[1] if len(args) > 1 else kwargs.get("user_code")
        assert code != "UNKNOWN", f"Lỗi G4.3: Không được gọi check_camera_access cho UNKNOWN! Nhận: {call}"

    # Kiểm tra person kết quả được đánh dấu chính xác là người lạ chưa xác thực
    assert len(persons) == 1
    p = persons[0]
    assert p.face_info is not None
    assert p.face_info.is_authorized is False
    assert p.face_info.access_reason == "Người lạ chưa xác thực"
    assert p.face_info.access_checked is True


@_with_patches
def test_no_roi_cold_cache_sends_single_check_with_full_frame_label(*_mocks):
    """
    Khi camera chưa vẽ ROI (giám sát toàn khung hình) và cache quyền chưa có:
    - process_frame chỉ gửi đúng 1 cuộc gọi check_camera_access tới Backend (không gửi đúp 2 luồng)
    - Nhãn ROI thống nhất là "Toàn khung hình"
    """
    pipeline = VideoPipeline(camera_code="CAM-005", enable_motion_gating=False)
    pipeline.roi_polygon = None
    pipeline.roi_polygons = []

    matcher = pipeline.face_matcher
    matcher.get_cached_access.return_value = None
    matcher.get_camera_area_name.return_value = "Phòng Họp"
    matcher.is_camera_public.return_value = False
    matcher.check_camera_access.return_value = (
        False,
        "[VÀO ROI: Toàn khung hình] Cấp độ truy cập không đủ",
        "Phòng Họp",
        "NONE",
        "INSUFFICIENT_ACCESS_LEVEL",
    )

    pipeline.human_detector.detect_and_track.return_value = [(1, BoundingBox(100.0, 100.0, 260.0, 480.0))]
    pipeline.face_detector.detect_best_face_in_crop.return_value = FaceDetectionResult(
        bbox=BoundingBox(140.0, 120.0, 210.0, 190.0), score=0.95
    )
    matcher.match_face.return_value = ("SE194249", "Nguyễn Hoàng Minh", 0.90, True, "NORMAL_USER")

    pipeline.process_frame(FRAME, current_time=1.0)
    # Chờ executor chạy xong các task async được submit trong frame
    if pipeline.access_executor:
        pipeline.access_executor.shutdown(wait=True)
    if getattr(pipeline, "access_log_executor", None) and pipeline.access_log_executor is not pipeline.access_executor:
        pipeline.access_log_executor.shutdown(wait=True)

    assert matcher.check_camera_access.call_count == 1
    call = matcher.check_camera_access.call_args
    assert call.kwargs.get("roi_label") == "Toàn khung hình"


INSIDE = BoundingBox(100, 350, 240, 550)
OUTSIDE = BoundingBox(100, 50, 240, 250)
ALLOW = AccessCheckResult(True, "Có quyền", "Phòng kiểm thử", "ACCESS_LEVEL")
DENY = AccessCheckResult(False, "Cấp độ không đủ", "Phòng kiểm thử", None, "INSUFFICIENT_ACCESS_LEVEL")


@pytest.fixture
def live_pipeline(monkeypatch):
    futures = []
    reply_ready = Event()
    with ExitStack() as stack:
        for target in PATCHES:
            stack.enter_context(patch(target))
        manager = stack.enter_context(patch("src.pipeline.video_pipeline.incident_recording_manager"))
        manager.is_recording.return_value = False
        pipeline = _make_pipeline()
        matcher = pipeline.face_matcher
        matcher.check_camera_access.return_value = ALLOW
        matcher.access_cache = {}
        matcher._access_cache_lock = Lock()
        # G1 uses the real cache fallback on a deadline, with an empty cache here.
        if hasattr(FaceMatcher, "access_unavailable"):
            matcher.access_unavailable.side_effect = FaceMatcher.access_unavailable.__get__(matcher)
        monkeypatch.setattr(pipeline.analysis_engine, "is_after_hours", lambda now: False)
        monkeypatch.setattr(pipeline, "_dispatch_alert_async", Mock())
        for executor in (pipeline.access_executor, pipeline.access_log_executor):
            submit = executor.submit

            def record_submission(*args, submit=submit, **kwargs):
                future = submit(*args, **kwargs)
                futures.append(future)
                return future

            monkeypatch.setattr(executor, "submit", record_submission)

        def wait_for_access():
            for future in futures:
                future.result(timeout=5)
            futures.clear()

        try:
            yield pipeline, wait_for_access, reply_ready
        finally:
            reply_ready.set()
            try:
                wait_for_access()
            finally:
                pipeline.stop()


def _detect_match(pipeline, code, box=INSIDE, score=0.90):
    matcher = pipeline.face_matcher
    matcher.match_face.return_value = (code, code, score, True, "STUDENT")
    pipeline.face_detector.detect_best_face_in_crop.side_effect = lambda *args, **kwargs: FaceDetectionResult(
        bbox=BoundingBox(box.x1 + 20, box.y1 + 10, box.x1 + 100, box.y1 + 90), score=0.95
    )


def _frame(pipeline, now, box=INSIDE, *, track_id=1, image=FRAME):
    pipeline.human_detector.detect_and_track.return_value = [(track_id, box)] if box is not None else []
    _, people, alerts = pipeline.process_frame(image, current_time=now, need_annotated=False)
    return people, alerts


def _entry_calls(pipeline):
    return [
        (call.args[1], call.kwargs["event_direction"])
        for call in pipeline.face_matcher.check_camera_access.call_args_list
        if call.kwargs.get("event_direction") is not None
    ]


@pytest.mark.parametrize("switch_inside", [True, False], ids=["inside", "outside"])
def test_live_identity_switch_records_one_entry_for_b(live_pipeline, monkeypatch, switch_inside):
    pipeline, wait_for_access, _ = live_pipeline
    monkeypatch.setattr(settings, "FACE_REVERIFY_MIN_INTERVAL_SECONDS", 0.15)
    monkeypatch.setattr(settings, "FACE_REVERIFY_SCORE_THRESHOLD", 0.82)
    # A may be reverified. B must score at least 0.05 higher on two consecutive matches.
    _detect_match(pipeline, "USER_A", score=0.76)
    _frame(pipeline, 1.0)
    wait_for_access()
    _frame(pipeline, 1.1)
    wait_for_access()
    pipeline.face_matcher.check_camera_access.reset_mock()

    _detect_match(pipeline, "USER_B", score=0.94)
    people, alerts = _frame(pipeline, 1.3)
    wait_for_access()
    assert people[0].face_info.matched_code == "USER_A"
    assert _entry_calls(pipeline) == []
    assert alerts == []

    switch_box = INSIDE if switch_inside else OUTSIDE
    _detect_match(pipeline, "USER_B", switch_box, score=0.94)
    people, alerts = _frame(pipeline, 1.6, switch_box)
    wait_for_access()
    assert people[0].face_info.matched_code == "USER_B"
    assert alerts == []
    if not switch_inside:
        assert _entry_calls(pipeline) == []
    _, alerts = _frame(pipeline, 1.7)
    wait_for_access()
    assert alerts == []
    assert _entry_calls(pipeline) == [("USER_B", "ENTRY")]
    assert pipeline.face_matcher.check_camera_access.call_count == 1
    assert pipeline.face_matcher.check_camera_access.call_args.kwargs["skip_cache"] is True


def test_known_track_entering_roi_submits_one_entry_with_pass_id(live_pipeline, monkeypatch):
    pipeline, wait_for_access, _ = live_pipeline
    # Keep the face unchecked after a failed prewarm so the first ROI frame must start a real ENTRY.
    pipeline.face_matcher.check_camera_access.side_effect = [TimeoutError("prewarm"), ALLOW]
    handler = Mock(wraps=pipeline._check_roi_pass_access)
    monkeypatch.setattr(pipeline, "_check_roi_pass_access", handler)
    _detect_match(pipeline, "USER_A", OUTSIDE)
    _frame(pipeline, 1.0, OUTSIDE)
    wait_for_access()
    assert pipeline.face_matcher.check_camera_access.call_count == 1
    assert pipeline.face_matcher.check_camera_access.call_args.kwargs["event_direction"] is None
    assert not pipeline.analysis_engine.active_tracks[1].face_info.access_checked

    people, _ = _frame(pipeline, 1.2)
    wait_for_access()
    assert not people[0].face_info.access_checked
    roi_pass = pipeline.analysis_engine._roi_pass_by_track[1]
    handler.assert_called_once()
    assert handler.call_args.args[0] == roi_pass.pass_id
    assert handler.call_args.args[1].matched_code == "USER_A"
    assert _entry_calls(pipeline) == [("USER_A", "ENTRY")]
    assert pipeline.face_matcher.check_camera_access.call_count == 2
    people, alerts = _frame(pipeline, 1.3)
    assert alerts == []
    assert people[0].security_display_state == "AUTHORIZED"


def test_face_first_recognized_after_leaving_roi_does_not_prewarm(live_pipeline):
    pipeline, wait_for_access, _ = live_pipeline
    pipeline.face_detector.detect_best_face_in_crop.return_value = None
    _frame(pipeline, 1.0)
    _detect_match(pipeline, "USER_A", OUTSIDE)
    _frame(pipeline, 1.4, OUTSIDE)
    wait_for_access()

    assert _entry_calls(pipeline) == [("USER_A", "ENTRY")]
    assert pipeline.face_matcher.check_camera_access.call_count == 1


def test_face_first_recognized_across_roi_checks_entry_without_prewarm(live_pipeline):
    pipeline, wait_for_access, _ = live_pipeline
    pipeline.set_roi_polygon([Point(300, 100), Point(450, 100), Point(450, 500), Point(300, 500)])
    left = BoundingBox(100, 150, 240, 350)
    right = BoundingBox(520, 150, 660, 350)
    pipeline.face_detector.detect_best_face_in_crop.return_value = None
    assert _frame(pipeline, 1.0, left)[1] == []

    pipeline.face_matcher.check_camera_access.return_value = DENY
    _detect_match(pipeline, "USER_A", right)
    crossing_frame = np.full_like(FRAME, 72)
    assert _frame(pipeline, 2.1, right, image=crossing_frame)[1] == []
    wait_for_access()

    _, alerts = _frame(pipeline, 2.2, None)
    alert, = alerts
    assert alert.event_type == "UNAUTHORIZED_PERSON"
    assert _entry_calls(pipeline) == [("USER_A", "ENTRY")]
    assert pipeline.face_matcher.check_camera_access.call_count == 1
    pipeline.io_executor.shutdown(wait=True)
    pipeline._dispatch_alert_async.assert_called_once()
    delivered = pipeline._dispatch_alert_async.call_args.args[1]
    assert delivered.shape == crossing_frame.shape
    assert np.all(crossing_frame == 72)
    assert not np.array_equal(delivered, crossing_frame)
    assert not np.all(delivered[int(right.y1) : int(right.y2), int(right.x1) : int(right.x2)] == 72)


def _run_delayed_access(live_pipeline, monkeypatch, scenario):
    pipeline, wait_for_access, reply_ready = live_pipeline
    submitted = Event()

    def backend(*args, **kwargs):
        submitted.set()
        if not reply_ready.wait(timeout=10):
            raise AssertionError("Test chưa giải phóng phản hồi kiểm quyền")
        return DENY

    monkeypatch.setattr(settings, "ACCESS_CHECK_TIMEOUT_SECONDS", 2.0)
    pipeline.face_matcher.check_camera_access.side_effect = backend
    _detect_match(pipeline, "USER_A")
    evidence = np.full_like(FRAME, 72)
    timeline = []

    def observe(now, box=INSIDE, *, frame=evidence):
        people, alerts = _frame(pipeline, now, box, image=frame)
        timeline.append((now, alerts))
        return people

    try:
        observe(1.0)
        assert submitted.wait(timeout=5), "Pipeline chưa gửi yêu cầu kiểm quyền bất đồng bộ"
        if scenario == "visible":
            observe(1.3)
            reply_ready.set()
            wait_for_access()
            observe(1.4)
            observe(1.5)
        elif scenario == "timeout":
            observe(2.4)
            observe(2.6)
            observe(3.1)
            observe(3.3)
            reply_ready.set()
            wait_for_access()
            observe(3.4)
        else:
            assert scenario == "lost"
            people = observe(2.6, None, frame=FRAME)
            assert not any(person.is_currently_visible for person in people)
            reply_ready.set()
            wait_for_access()
            observe(2.7, None, frame=FRAME)
            observe(3.3, None, frame=FRAME)
        return timeline, evidence
    finally:
        reply_ready.set()


@pytest.mark.parametrize(("scenario", "alert_at", "status"), [
    pytest.param("visible", 1.4, None, id="visible-deny"),
    pytest.param("timeout", 3.3, "UNVERIFIED_TIMEOUT", id="timeout"),
    pytest.param("lost", 2.7, None, id="lost-deny"),
])
def test_async_access_concludes_once_in_real_pipeline(
    live_pipeline, monkeypatch, scenario, alert_at, status
):
    pipeline, _, _ = live_pipeline
    timeline, evidence = _run_delayed_access(live_pipeline, monkeypatch, scenario)
    emitted = [(now, alert) for now, alerts in timeline for alert in alerts]
    assert [(now, alert.event_type, alert.verification_status) for now, alert in emitted] == [
        (alert_at, "UNAUTHORIZED_PERSON", status),
    ]
    alert = emitted[0][1]
    assert alert.roi_session_id == pipeline.analysis_engine._roi_pass_by_track[1].pass_id
    assert _entry_calls(pipeline) == [("USER_A", "ENTRY")]
    assert pipeline.face_matcher.check_camera_access.call_count == 1
    if scenario == "timeout":
        assert alert.details.splitlines()[1] == (
            "Lý do: Chưa xác minh được quyền vào (Backend không phản hồi / quá thời gian)"
        )
    pipeline.io_executor.shutdown(wait=True)
    pipeline._dispatch_alert_async.assert_called_once()
    delivered = pipeline._dispatch_alert_async.call_args.args[1]
    assert delivered.shape == evidence.shape
    assert np.all(evidence == 72)
    assert not np.array_equal(delivered, evidence)
    assert not np.all(delivered[int(INSIDE.y1) : int(INSIDE.y2), int(INSIDE.x1) : int(INSIDE.x2)] == 72)


def test_alert_snapshot_override_takes_priority_and_is_consumed(live_pipeline):
    pipeline, _, _ = live_pipeline
    alert = SecurityAlertEvent(camera_code=pipeline.camera_code, event_type="UNAUTHORIZED_PERSON", track_id=1)
    evidence = np.full_like(FRAME, 72)
    override = np.full_like(FRAME, 42)
    alert.evidence_frame = evidence
    pipeline._alert_snapshot_overrides[alert.event_id] = override

    assert pipeline._snapshot_for_alert(alert, FRAME) is override
    assert alert.event_id not in pipeline._alert_snapshot_overrides
    assert pipeline._snapshot_for_alert(alert, FRAME) is evidence
    alert.evidence_frame = None
    assert pipeline._snapshot_for_alert(alert, FRAME) is FRAME


def test_access_latency_records_verified_track_but_not_inherited_track(live_pipeline):
    pipeline, wait_for_access, _ = live_pipeline
    _detect_match(pipeline, "USER_A")
    _frame(pipeline, 1.0)
    stats = pipeline._tracks[1].stats
    assert stats["access_checked_time"] is None
    wait_for_access()

    _frame(pipeline, 1.2)
    assert stats["access_checked_time"] == 1.2
    assert stats["latency_logged"] is True

    pipeline.face_detector.detect_best_face_in_crop.side_effect = None
    pipeline.face_detector.detect_best_face_in_crop.return_value = None
    people, alerts = _frame(pipeline, 1.5, track_id=2)
    inherited = next(person for person in people if person.track_id == 2)
    assert inherited.is_inherited_identity and inherited.face_info.access_checked
    assert pipeline._tracks[2].stats["access_checked_time"] is None
    assert alerts == []


def test_daytime_sleep_discards_roi_pass_before_access_callback(live_pipeline):
    pipeline, wait_for_access, reply_ready = live_pipeline
    requested = Event()

    def backend(*args, **kwargs):
        requested.set()
        if not reply_ready.wait(timeout=10):
            raise AssertionError("Test chưa giải phóng phản hồi kiểm quyền")
        return DENY

    pipeline.face_matcher.check_camera_access.side_effect = backend
    _detect_match(pipeline, "USER_A")
    _frame(pipeline, 1.0)
    assert requested.wait(timeout=5)

    engine = pipeline.analysis_engine
    assert engine.roi_passes and engine._roi_pass_by_track
    assert engine._visible_roi_boxes and engine._prev_frame_track_ids
    asleep, errors = parse_detection_settings({"day_enabled": False, "night_enabled": True})
    assert not errors
    pipeline.apply_detection_settings(asleep)
    people, alerts = _frame(pipeline, 1.1)
    assert pipeline._is_daytime_sleeping
    assert not engine.roi_passes and not engine._roi_pass_by_track
    assert not engine._visible_roi_boxes and not engine._prev_frame_track_ids
    assert people == alerts == []
    reply_ready.set()
    wait_for_access()

    awake, errors = parse_detection_settings({"day_enabled": True, "night_enabled": True})
    assert not errors
    pipeline.apply_detection_settings(awake)
    assert _frame(pipeline, 1.2, None) == ([], [])


def test_lost_inside_emits_main_info_log_even_with_track_debug_disabled(live_pipeline, monkeypatch, caplog):
    pipeline, _, _ = live_pipeline
    monkeypatch.setattr(settings, "AI_TRACK_DEBUG_LOG", False)
    pipeline.face_detector.detect_best_face_in_crop.return_value = None
    pipeline.face_matcher.match_face.return_value = None
    with caplog.at_level("INFO", logger="src.core.frame_analysis_engine"):
        assert _frame(pipeline, 1.0)[1] == []
        assert _frame(pipeline, 1.4)[1] == []
        _, alerts = _frame(pipeline, 3.0, None)
        assert _frame(pipeline, 3.1, None)[1] == []

    assert [alert.event_type for alert in alerts] == ["UNKNOWN_PERSON"]
    assert [
        record.message for record in caplog.records if "biến mất trong ROI khi chưa xác thực" in record.message
    ] == [
        "🫥 [FrameAnalysisEngine:CAM-G4-TEST] Track #1 biến mất trong ROI khi chưa xác thực "
        "(1.6s không thấy) -> chốt cảnh báo người lạ"
    ]
