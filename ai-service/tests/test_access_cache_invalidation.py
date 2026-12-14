"""
Unit tests cho luồng xoá access_cache & recheck track ngay khi Backend thu hồi / kết thúc sớm đơn:
- FaceMatcher.invalidate_access_cache
- VideoPipeline.invalidate_access_for_users -> kích hoạt force_recheck ngay ở frame kế tiếp
- EdgeAgent nhận MQTT topic campus/edge/events/access
"""
import json
import time
from types import SimpleNamespace
from unittest.mock import MagicMock, patch

import numpy as np

from src.core.entity import BoundingBox, FaceDetectionResult, TrackedPerson
from src.core.face_matcher import AccessCheckResult, FaceMatcher
from src.integration.edge_agent import EdgeMqttAgent
from src.pipeline.video_pipeline import VideoPipeline


def test_face_matcher_invalidate_access_cache_selective_and_all():
    matcher = object.__new__(FaceMatcher)
    matcher._access_cache_lock = __import__("threading").Lock()
    future = time.time() + 60.0
    matcher.access_cache = {
        "CAM-001:SE198765": (True, "OK", "Phòng Họp", future, "ACCESS_REQUEST", None),
        "CAM-005:SE198765": (True, "OK", "Phòng Họp", future, "ACCESS_REQUEST", None),
        "CAM-005:SE999999": (True, "OK", "Phòng Họp", future, "ACCESS_REQUEST", None),
    }

    removed = matcher.invalidate_access_cache(["SE198765"])
    assert removed == 2
    assert "CAM-001:SE198765" not in matcher.access_cache
    assert "CAM-005:SE198765" not in matcher.access_cache
    assert "CAM-005:SE999999" in matcher.access_cache

    removed_all = matcher.invalidate_access_cache(None)
    assert removed_all == 1
    assert matcher.access_cache == {}


@patch("src.pipeline.video_pipeline.get_security_mqtt_client")
@patch("src.pipeline.video_pipeline.StorageService")
@patch("src.pipeline.video_pipeline.FaceMatcher")
@patch("src.pipeline.video_pipeline.FaceDetector")
@patch("src.pipeline.video_pipeline.HumanDetector")
def test_video_pipeline_invalidate_triggers_immediate_recheck_and_flips_unauthorized(*_mocks):
    pipeline = VideoPipeline(camera_code="CAM-005", enable_motion_gating=False)
    pipeline.roi_polygon = None
    pipeline.roi_polygons = []

    matcher = pipeline.face_matcher
    matcher.get_camera_area_name.return_value = "Phòng Họp"
    matcher.is_camera_public.return_value = False
    matcher.get_cached_access.return_value = None
    matcher.invalidate_access_cache = MagicMock(return_value=1)

    box = BoundingBox(100.0, 100.0, 260.0, 480.0)
    person = TrackedPerson(track_id=7, bbox=box)
    person.has_entered_roi = True
    person.was_in_roi = True
    person.is_in_roi = True
    person.roi_entry_logged = True
    person.security_display_state = "AUTHORIZED"
    person.expires_at = time.time() + 3600.0
    person.face_detected = True
    person.face_info = FaceDetectionResult(
        bbox=BoundingBox(140.0, 120.0, 210.0, 190.0),
        score=0.95,
        matched_code="SE198765",
        matched_name="Phan Gia Anh",
        is_authorized=True,
        access_checked=True,
        access_source="ACCESS_REQUEST",
        access_reason="Có đơn xin quyền hợp lệ",
        expires_at=person.expires_at,
    )
    pipeline.analysis_engine.active_tracks[7] = person

    pipeline.human_detector.detect_and_track.return_value = [(7, box)]
    matcher.check_camera_access.return_value = AccessCheckResult(
        False,
        "[VÀO ROI: Toàn khung hình] Cấp độ truy cập không đủ",
        "Phòng Họp",
        "NONE",
        None,
    )

    pipeline.invalidate_access_for_users(["SE198765"])
    matcher.invalidate_access_cache.assert_called_once_with(["SE198765"])

    frame = np.full((600, 800, 3), 120, dtype=np.uint8)
    # Frame 1: tiêu thụ invalidation -> expires_at chạm mốc -> gửi force_recheck tới Backend
    pipeline.process_frame(frame, current_time=100.0)
    if pipeline.access_log_executor:
        pipeline.access_log_executor.shutdown(wait=True)
    if pipeline.access_executor and pipeline.access_executor is not pipeline.access_log_executor:
        pipeline.access_executor.shutdown(wait=True)

    assert matcher.check_camera_access.call_count == 1
    assert matcher.check_camera_access.call_args.kwargs.get("skip_cache") is True
    # G1 applies the recheck result through the ROI pass, not through window_recheck_result_ready; frame 2 shows the effect.

    # Frame 2: engine đọc window_recheck_result_ready -> đổi trạng thái sang UNAUTHORIZED và phát cảnh báo
    _, alerts, _ = pipeline.analysis_engine.process_frame(
        detected_tracks=[(7, box)],
        roi_polygons=pipeline.roi_polygons,
        frame_size=(800, 600),
        camera_code="CAM-005",
        current_time=100.1,
    )
    assert person.security_display_state == "UNAUTHORIZED"
    assert any(a.event_type == "UNAUTHORIZED_PERSON" for a in alerts)


def test_edge_agent_handles_access_invalidate_mqtt_event():
    default_pipe = MagicMock()
    default_pipe.invalidate_access_for_users.return_value = 1
    worker_pipe = MagicMock()
    worker_pipe.invalidate_access_for_users.return_value = 2
    worker = SimpleNamespace(pipeline=worker_pipe)

    agent = EdgeMqttAgent(
        mqtt_client_wrapper=None,
        storage=None,
        active_workers={"CAM-005": worker},
        default_pipeline_getter=lambda: default_pipe,
    )
    payload = json.dumps({"action": "INVALIDATE_ACCESS", "user_codes": ["SE198765"]}).encode("utf-8")
    agent.handle_message("campus/edge/events/access", payload)

    default_pipe.invalidate_access_for_users.assert_called_once_with(["SE198765"])
    worker_pipe.invalidate_access_for_users.assert_called_once_with(["SE198765"])
