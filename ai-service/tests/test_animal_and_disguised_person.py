import os
import sys
import numpy as np
from datetime import datetime
from zoneinfo import ZoneInfo

# Ensure ai-service/src is importable
AI_SERVICE_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if AI_SERVICE_DIR not in sys.path:
    sys.path.insert(0, AI_SERVICE_DIR)

# Provide dummy env vars required by Settings if not set
os.environ.setdefault("POSTGRES_PASSWORD", "testpass")
os.environ.setdefault("MINIO_ACCESS_KEY", "testminio")
os.environ.setdefault("MINIO_SECRET_KEY", "testsecret123")

from src.core.entity import BoundingBox, TrackedPerson
from src.core.human_detector import HumanDetector
from src.core.frame_analysis_engine import FrameAnalysisEngine
from src.utils.visualizer import FrameVisualizer


class _FakeTensor:
    def __init__(self, val):
        self._val = np.array(val, dtype=np.float32)

    def cpu(self):
        return self

    def numpy(self):
        return self._val


class _FakeBox:
    def __init__(self, xyxy, conf, cls_id, track_id=1):
        self.xyxy = [_FakeTensor(xyxy)]
        self.conf = [_FakeTensor(conf)]
        self.cls = [_FakeTensor(cls_id)]
        self.id = [_FakeTensor(track_id)]


class _FakeResult:
    def __init__(self, boxes):
        self.boxes = boxes


class _FakeYoloModel:
    def __init__(self, boxes, names):
        self._boxes = boxes
        self.names = names
        self.last_call_kwargs = None
        self.last_track_kwargs = None
        self.predictor = None

    def __call__(self, **kwargs):
        self.last_call_kwargs = kwargs
        return [_FakeResult(self._boxes)]

    def track(self, **kwargs):
        self.last_track_kwargs = kwargs
        return [_FakeResult(self._boxes)]


def _detector_with(boxes, names, policies=None):
    detector = HumanDetector.__new__(HumanDetector)
    detector.conf_threshold = 0.35
    detector.animal_conf_threshold = 0.30
    detector.device = "cpu"
    detector._precision_kwargs = {}
    detector.tracker_config = "bytetrack.yaml"
    detector.track_buffer = 20
    detector.model = _FakeYoloModel(boxes, names)
    detector._init_class_map(policies)
    return detector


def test_parse_yolo_boxes_separates_person_and_animal():
    boxes = [
        # Person (valid)
        _FakeBox([100, 100, 160, 260], conf=0.85, cls_id=0, track_id=1),
        # Dog (small wide box: h=18, w=24 -> valid for animal, would be rejected for person)
        _FakeBox([200, 200, 224, 218], conf=0.72, cls_id=16, track_id=2),
        # Too small animal (h=10, w=10 -> rejected)
        _FakeBox([300, 300, 310, 310], conf=0.90, cls_id=15, track_id=3),
    ]

    detector = _detector_with(boxes, {0: "person", 15: "cat", 16: "dog"})
    parsed = detector._parse_yolo_boxes(boxes, with_track_id=True)
    assert len(parsed) == 2

    tid1, b1 = parsed[0]
    assert tid1 == 1
    assert b1.object_type == "person"
    assert b1.class_id == 0
    assert b1.class_name == "person"

    tid2, b2 = parsed[1]
    assert tid2 == 2
    assert b2.object_type == "animal"
    assert b2.class_id == 16
    assert b2.class_name == "dog"


def test_detector_passes_agnostic_nms_and_multiclass_args():
    detector = _detector_with(
        [_FakeBox([10, 10, 80, 150], conf=0.8, cls_id=0, track_id=5)],
        {0: "person", 14: "bird", 15: "cat", 16: "dog", 21: "bear", 77: "teddy bear"},
    )
    fake_model = detector.model

    frame = np.zeros((240, 320, 3), dtype=np.uint8)
    res_det = detector.detect(frame)
    assert len(res_det) == 1
    assert fake_model.last_call_kwargs["agnostic_nms"] is True
    assert fake_model.last_call_kwargs["classes"] == [0, 14, 15, 16, 21, 77]
    assert fake_model.last_call_kwargs["conf"] == 0.30

    res_trk = detector.detect_and_track(frame, persist=True)
    assert len(res_trk) == 1
    assert fake_model.last_track_kwargs["agnostic_nms"] is True
    assert fake_model.last_track_kwargs["classes"] == [0, 14, 15, 16, 21, 77]


def test_engine_emits_animal_intrusion_and_skips_access_log():
    engine = FrameAnalysisEngine(after_hour_start="22:00", after_hour_end="06:00")
    animal_bbox = BoundingBox(
        x1=100, y1=100, x2=180, y2=160, confidence=0.80,
        class_id=16, class_name="dog", object_type="animal"
    )
    t0 = 1000.0
    _, alerts1, logs1 = engine.process_frame(
        detected_tracks=[(10, animal_bbox)],
        camera_code="CAM-001",
        area_name="Phòng Lab",
        is_public_area=False,
        current_time=t0,
    )
    assert alerts1 == []
    assert logs1 == []

    _, alerts2, logs2 = engine.process_frame(
        detected_tracks=[(10, animal_bbox)],
        camera_code="CAM-001",
        area_name="Phòng Lab",
        is_public_area=False,
        current_time=t0 + 0.5,
    )
    assert logs2 == []
    assert len(alerts2) == 1
    assert alerts2[0].event_type == "ANIMAL_INTRUSION"
    assert "động vật" in alerts2[0].details.lower()
    assert engine.active_tracks[10].security_display_state == "ANIMAL"

    # Subsequent frame within cooldown should not duplicate alert
    _, alerts3, logs3 = engine.process_frame(
        detected_tracks=[(10, animal_bbox)],
        camera_code="CAM-001",
        area_name="Phòng Lab",
        is_public_area=False,
        current_time=t0 + 1.0,
    )
    assert alerts3 == []
    assert logs3 == []


def test_engine_reclassifies_upright_mascot_costume_as_disguised_person():
    engine = FrameAnalysisEngine(after_hour_start="22:00", after_hour_end="06:00")
    # Upright teddy bear / mascot (w=60, h=140 -> ar=2.33 >= 1.1)
    mascot_bbox = BoundingBox(
        x1=100, y1=40, x2=160, y2=180, confidence=0.75,
        class_id=3, class_name="teddy bear", object_type="animal"
    )
    t0 = 1500.0
    engine.process_frame(
        detected_tracks=[(15, mascot_bbox)],
        camera_code="CAM-003",
        area_name="Cổng chính",
        is_public_area=True,
        current_time=t0,
    )
    _, alerts, logs = engine.process_frame(
        detected_tracks=[(15, mascot_bbox)],
        camera_code="CAM-003",
        area_name="Cổng chính",
        is_public_area=True,
        current_time=t0 + 0.4,
    )
    assert logs == []
    assert len(alerts) == 1
    assert alerts[0].event_type == "DISGUISED_PERSON"
    assert engine.active_tracks[15].security_display_state == "DISGUISED"


def test_engine_emits_disguised_person_in_roi_even_public_daytime():
    engine = FrameAnalysisEngine(
        after_hour_start="22:00",
        after_hour_end="06:00",
        access_grace_period=1.0,
    )
    # Close-range person box (h=140 >= 120), no face detected for >= 4.0s -> disguised/masked candidate
    person_bbox = BoundingBox(
        x1=100, y1=40, x2=170, y2=180, confidence=0.88,
        class_id=0, class_name="person", object_type="person"
    )
    t0 = 2000.0
    _, alerts1, _ = engine.process_frame(
        detected_tracks=[(20, person_bbox)],
        camera_code="CAM-002",
        area_name="Sảnh chính",
        is_public_area=True,
        current_time=t0,
    )
    assert alerts1 == []

    _, alerts2, _ = engine.process_frame(
        detected_tracks=[(20, person_bbox)],
        camera_code="CAM-002",
        area_name="Sảnh chính",
        is_public_area=True,
        current_time=t0 + 4.5,
    )
    assert len(alerts2) == 1
    assert alerts2[0].event_type == "DISGUISED_PERSON"
    assert engine.active_tracks[20].security_display_state == "DISGUISED"

    # No duplicate on next frame
    _, alerts3, _ = engine.process_frame(
        detected_tracks=[(20, person_bbox)],
        camera_code="CAM-002",
        area_name="Sảnh chính",
        is_public_area=True,
        current_time=t0 + 5.0,
    )
    assert alerts3 == []


def test_engine_after_hours_animal_still_reports_animal_intrusion():
    engine = FrameAnalysisEngine(after_hour_start="22:00", after_hour_end="06:00")
    t_night = datetime(2026, 11, 26, 23, 0, 0, tzinfo=ZoneInfo("Asia/Ho_Chi_Minh")).timestamp()
    cat_bbox = BoundingBox(
        x1=50, y1=50, x2=90, y2=80, confidence=0.78,
        class_id=15, class_name="cat", object_type="animal"
    )
    engine.process_frame([(30, cat_bbox)], camera_code="CAM-004", current_time=t_night)
    _, alerts, _ = engine.process_frame([(30, cat_bbox)], camera_code="CAM-004", current_time=t_night + 0.5)
    assert len(alerts) == 1
    assert alerts[0].event_type == "ANIMAL_INTRUSION"
    assert "động vật" in alerts[0].details.lower()


def test_visualizer_renders_animal_and_disguised_states():
    frame = np.zeros((300, 400, 3), dtype=np.uint8)
    p_animal = TrackedPerson(
        track_id=1,
        bbox=BoundingBox(20, 20, 100, 90, confidence=0.8, class_id=16, class_name="dog", object_type="animal"),
        class_id=16,
        class_name="dog",
        object_type="animal",
        is_in_roi=True,
        security_display_state="ANIMAL",
    )
    p_disguised = TrackedPerson(
        track_id=2,
        bbox=BoundingBox(150, 20, 230, 180, confidence=0.9, class_id=0, class_name="person", object_type="person"),
        class_id=0,
        class_name="person",
        object_type="person",
        is_in_roi=True,
        security_display_state="DISGUISED",
    )
    out = FrameVisualizer.draw_tracked_persons(frame, [p_animal, p_disguised])
    assert out.shape == (300, 400, 3)
    assert out.sum() > 0


def test_load_yolo_world_sets_generic_person_and_animal_classes(monkeypatch):
    import src.core.human_detector as hd

    called = {}

    class _FakeWorld:
        def __init__(self, path):
            called["path"] = path

        def set_classes(self, vocab):
            called["vocab"] = vocab
            self.names = dict(enumerate(vocab))

    monkeypatch.setattr(hd, "YOLOWorld", _FakeWorld)
    detector = HumanDetector.__new__(HumanDetector)
    detector.model = detector._load_yolo_model("yolov8s-worldv2.pt")
    detector._init_class_map(None)
    assert called["path"] == "yolov8s-worldv2.pt"
    assert called["vocab"] == ["person", "animal"]
    assert detector.track_classes == [0, 1]
    detector.set_class_policies({"animal": "IGNORE"})
    assert detector.track_classes == [0]


def test_pose_orientation_distinguishes_masked_facing_vs_back_turned():
    from src.core.pose_orientation import PoseOrientationChecker

    # Masked person facing camera: nose/eyes conf high
    kps_facing = np.zeros((17, 3), dtype=np.float32)
    kps_facing[0] = [204, 112, 0.86]
    kps_facing[1] = [209, 105, 0.68]
    kps_facing[2] = [201, 105, 0.59]
    kps_facing[5] = [247, 153, 0.99]
    kps_facing[6] = [174, 149, 0.99]
    assert PoseOrientationChecker.is_facing_from_keypoints(kps_facing) is True

    # Back-turned person: nose/eyes conf ~0.01, ears/shoulders >= 0.85
    kps_back = np.zeros((17, 3), dtype=np.float32)
    kps_back[0] = [330, 202, 0.014]
    kps_back[1] = [321, 185, 0.007]
    kps_back[2] = [340, 185, 0.004]
    kps_back[3] = [278, 193, 0.93]
    kps_back[4] = [369, 196, 0.87]
    kps_back[5] = [216, 305, 0.95]
    kps_back[6] = [423, 310, 0.95]
    assert PoseOrientationChecker.is_facing_from_keypoints(kps_back) is False

    # Crawling person seen from behind/profile: only 1 side eye (0.45), l_sh.x < r_sh.x -> False
    kps_crawl = np.zeros((17, 3), dtype=np.float32)
    kps_crawl[0] = [38.9, 18.6, 0.234]
    kps_crawl[1] = [39.0, 14.7, 0.452]
    kps_crawl[2] = [42.9, 15.5, 0.006]
    kps_crawl[3] = [44.6, 16.1, 0.993]
    kps_crawl[5] = [48.5, 38.3, 0.993]
    kps_crawl[6] = [71.7, 37.7, 0.985]
    assert PoseOrientationChecker.is_facing_from_keypoints(kps_crawl) is False


def test_engine_back_turned_person_is_unknown_not_disguised():
    engine = FrameAnalysisEngine(
        after_hour_start="22:00",
        after_hour_end="06:00",
        access_grace_period=1.0,
    )
    person_bbox = BoundingBox(
        x1=100, y1=40, x2=240, y2=280, confidence=0.92,
        class_id=0, class_name="person", object_type="person"
    )
    t0 = 3000.0
    engine.process_frame([(40, person_bbox)], camera_code="CAM-002", is_public_area=False, current_time=t0)
    # Pose checker determined person is facing away
    engine.active_tracks[40].is_facing_camera = False

    _, alerts, _ = engine.process_frame([(40, person_bbox)], camera_code="CAM-002", is_public_area=False, current_time=t0 + 4.5)
    assert len(alerts) == 1
    assert alerts[0].event_type == "UNKNOWN_PERSON"
    assert engine.active_tracks[40].security_display_state == "UNKNOWN"


def test_masked_face_detected_by_scrfd_triggers_disguised_person():
    from src.core.pose_orientation import PoseOrientationChecker
    from src.core.entity import FaceDetectionResult

    # Synthetic face crop: skin upper strip (BGR ~150,175,210), red mask lower strip (BGR ~20,20,200)
    face_crop = np.zeros((100, 100, 3), dtype=np.uint8)
    face_crop[:50, :] = [150, 175, 210]
    face_crop[50:, :] = [20, 20, 200]
    assert PoseOrientationChecker.is_face_masked(face_crop) is True

    # Normal skin face crop -> False
    normal_crop = np.full((100, 100, 3), [150, 175, 210], dtype=np.uint8)
    assert PoseOrientationChecker.is_face_masked(normal_crop) is False

    # Medium-distance masked face crop (e.g. 64x36, >= 24px and < 40px) -> True
    small_masked = np.zeros((64, 36, 3), dtype=np.uint8)
    small_masked[:32, :] = [150, 175, 210]
    small_masked[32:, :] = [20, 20, 200]
    assert PoseOrientationChecker.is_face_masked(small_masked) is True

    engine = FrameAnalysisEngine(after_hour_start="22:00", after_hour_end="06:00", access_grace_period=1.0)
    person_bbox = BoundingBox(50, 20, 250, 420, confidence=0.92, class_id=0, class_name="person", object_type="person")
    t0 = 4000.0
    face_res = FaceDetectionResult(bbox=BoundingBox(110, 40, 190, 140), score=0.73, is_masked=True)
    engine.pending_faces[50] = face_res
    engine.process_frame([(50, person_bbox)], camera_code="CAM-005", is_public_area=False, current_time=t0)
    _, alerts, _ = engine.process_frame([(50, person_bbox)], camera_code="CAM-005", is_public_area=False, current_time=t0 + 4.5)
    assert len(alerts) == 1
    assert alerts[0].event_type == "DISGUISED_PERSON"
    assert engine.active_tracks[50].security_display_state == "DISGUISED"


# ---------------------------------------------------------------------------
# V185: công tắc ANIMAL_INTRUSION / DISGUISED_PERSON theo camera
# ---------------------------------------------------------------------------

def _run_twice(engine, track_id, bbox, camera_code, is_public_area, t0, dt):
    engine.process_frame([(track_id, bbox)], camera_code=camera_code, is_public_area=is_public_area, current_time=t0)
    _, alerts, _ = engine.process_frame(
        [(track_id, bbox)], camera_code=camera_code, is_public_area=is_public_area, current_time=t0 + dt
    )
    return alerts


def test_parse_animal_and_disguised_switches():
    from src.core.alert_gate import AlertGate
    from src.pipeline.detection_settings import DetectionSettings, parse_detection_settings

    d, errors = parse_detection_settings({"animal_alert_enabled": False, "disguised_alert_enabled": False})
    assert errors == []
    assert d.alert_gate() == AlertGate(animal=False, disguised=False)
    # Backend cũ chưa gửi hai khoá -> bật như trước V185
    d_old, _ = parse_detection_settings({"day_enabled": True})
    assert d_old.animal_alert_enabled and d_old.disguised_alert_enabled
    assert DetectionSettings().animal_alert_enabled


def test_animal_alert_disabled_for_camera_draws_but_does_not_alert():
    from src.core.alert_gate import AlertGate

    engine = FrameAnalysisEngine(after_hour_start="22:00", after_hour_end="06:00")
    engine.alert_gate = AlertGate(animal=False)
    dog = BoundingBox(x1=100, y1=100, x2=180, y2=160, confidence=0.8, class_id=16, class_name="dog", object_type="animal")
    assert _run_twice(engine, 10, dog, "CAM-A", False, 1000.0, 0.5) == []
    assert engine.active_tracks[10].security_display_state == "ANIMAL"


def test_mascot_falls_back_to_animal_when_disguised_disabled():
    from src.core.alert_gate import AlertGate

    engine = FrameAnalysisEngine(after_hour_start="22:00", after_hour_end="06:00")
    engine.alert_gate = AlertGate(disguised=False)
    mascot = BoundingBox(x1=100, y1=40, x2=160, y2=180, confidence=0.75,
                         class_id=3, class_name="teddy bear", object_type="animal")
    alerts = _run_twice(engine, 15, mascot, "CAM-B", True, 1500.0, 0.4)
    assert [a.event_type for a in alerts] == ["ANIMAL_INTRUSION"]

    engine2 = FrameAnalysisEngine(after_hour_start="22:00", after_hour_end="06:00")
    engine2.alert_gate = AlertGate(animal=False, disguised=False)
    assert _run_twice(engine2, 15, mascot, "CAM-B", True, 1500.0, 0.4) == []


def test_disguised_disabled_close_faceless_person_follows_stranger_rule():
    from src.core.alert_gate import AlertGate

    person = BoundingBox(x1=100, y1=40, x2=170, y2=180, confidence=0.88,
                         class_id=0, class_name="person", object_type="person")
    # Daytime (FrameAnalysisEngine mặc định 22:00-06:00; t0 rơi vào giờ nào cũng được vì ép is_after_hours)
    engine = FrameAnalysisEngine(after_hour_start="22:00", after_hour_end="06:00", access_grace_period=1.0)
    engine.is_after_hours = lambda *_: False
    engine.alert_gate = AlertGate(unknown=False, disguised=False)
    assert _run_twice(engine, 20, person, "CAM-C", True, 2000.0, 4.5) == []

    engine2 = FrameAnalysisEngine(after_hour_start="22:00", after_hour_end="06:00", access_grace_period=1.0)
    engine2.is_after_hours = lambda *_: False
    engine2.alert_gate = AlertGate(unknown=True, disguised=False)
    alerts = _run_twice(engine2, 20, person, "CAM-C", False, 2000.0, 4.5)
    assert [a.event_type for a in alerts] == ["UNKNOWN_PERSON"]


def test_lying_person_and_overlapping_animal_false_positive_stay_person():
    # 1. Lying human with wide horizontal box (w=300, h=40 -> ar=0.133) must stay person
    # 2. Overlapping low-conf dog false positive on same region must be suppressed
    boxes = [
        _FakeBox([100, 300, 400, 340], conf=0.45, cls_id=0, track_id=1),
        _FakeBox([110, 295, 390, 345], conf=0.35, cls_id=16, track_id=2),
    ]
    detector = _detector_with(boxes, {0: "person", 15: "cat", 16: "dog"})
    parsed = detector._parse_yolo_boxes(boxes, with_track_id=True)
    assert len(parsed) == 1
    assert parsed[0][1].object_type == "person"


def test_established_person_ducking_never_flips_to_animal_intrusion():
    engine = FrameAnalysisEngine(after_hour_start="22:00", after_hour_end="06:00")
    standing = BoundingBox(
        x1=100, y1=50, x2=200, y2=320, confidence=0.88,
        class_id=0, class_name="person", object_type="person"
    )
    ducking_misclassified = BoundingBox(
        x1=100, y1=180, x2=240, y2=325, confidence=0.38,
        class_id=16, class_name="dog", object_type="animal"
    )
    t0 = 1000.0
    engine.process_frame([(1, standing)], camera_code="CAM-001", is_public_area=False, current_time=t0)
    engine.process_frame([(1, standing)], camera_code="CAM-001", is_public_area=False, current_time=t0 + 0.3)

    # Same track ID misclassified as dog when person ducks/lies down -> must stay person
    _, alerts_same, _ = engine.process_frame(
        [(1, ducking_misclassified)], camera_code="CAM-001", is_public_area=False, current_time=t0 + 0.6
    )
    assert engine.active_tracks[1].object_type == "person"
    assert all(a.event_type != "ANIMAL_INTRUSION" for a in alerts_same)

    # New track ID at overlapping spot when person drops down -> inherits person, no ANIMAL_INTRUSION
    _, alerts_new_tid, _ = engine.process_frame(
        [(2, ducking_misclassified)], camera_code="CAM-001", is_public_area=False, current_time=t0 + 0.9
    )
    assert engine.active_tracks[2].object_type == "person"
    assert all(a.event_type != "ANIMAL_INTRUSION" for a in alerts_new_tid)


def test_pose_checker_auto_device_normalized_and_low_conf_not_disguised():
    from src.core.pose_orientation import PoseOrientationChecker

    checker = PoseOrientationChecker(model_path="", device="auto")
    assert checker.device is None

    # Overhead body keypoints only (no front face visible, hips/legs >= 0.40) -> False
    kps_overhead = np.zeros((17, 3), dtype=np.float32)
    kps_overhead[11] = [100, 120, 0.90]
    kps_overhead[12] = [140, 120, 0.88]
    assert PoseOrientationChecker.is_facing_from_keypoints(kps_overhead) is False

    # Low-confidence faceless person box (0.38 < 0.55) must not escalate to DISGUISED_PERSON
    engine = FrameAnalysisEngine(after_hour_start="22:00", after_hour_end="06:00", access_grace_period=1.0)
    low_conf_box = BoundingBox(
        x1=400, y1=230, x2=600, y2=530, confidence=0.38,
        class_id=0, class_name="person", object_type="person"
    )
    engine.process_frame([(3, low_conf_box)], camera_code="CAM-001", is_public_area=True, current_time=1000.0)
    _, alerts, _ = engine.process_frame(
        [(3, low_conf_box)], camera_code="CAM-001", is_public_area=True, current_time=1005.0
    )
    assert all(a.event_type != "DISGUISED_PERSON" for a in alerts)


def test_live_cadence_upgrades_unknown_to_disguised_after_dwell():
    engine = FrameAnalysisEngine(after_hour_start="22:00", after_hour_end="06:00", access_grace_period=1.5)
    engine.is_after_hours = lambda *_: False
    masked_intruder = BoundingBox(
        x1=180, y1=60, x2=420, y2=480, confidence=0.70,
        class_id=0, class_name="person", object_type="person"
    )
    t0 = 3000.0
    engine.process_frame([(1, masked_intruder)], camera_code="CAM-LIVE", is_public_area=False, current_time=t0)
    engine.active_tracks[1].is_facing_camera = True
    # At 2.0s UNKNOWN_PERSON fires first; at 4.5s it must still upgrade once to DISGUISED_PERSON
    _, alerts_2s, _ = engine.process_frame([(1, masked_intruder)], camera_code="CAM-LIVE", is_public_area=False, current_time=t0 + 2.0)
    assert [a.event_type for a in alerts_2s] == ["UNKNOWN_PERSON"]

    _, alerts_45s, _ = engine.process_frame([(1, masked_intruder)], camera_code="CAM-LIVE", is_public_area=False, current_time=t0 + 4.5)
    assert [a.event_type for a in alerts_45s] == ["DISGUISED_PERSON"]
    assert engine.active_tracks[1].security_display_state == "DISGUISED"

    # Must not spam duplicate DISGUISED_PERSON on next frame
    _, alerts_5s, _ = engine.process_frame([(1, masked_intruder)], camera_code="CAM-LIVE", is_public_area=False, current_time=t0 + 5.0)
    assert alerts_5s == []


def test_is_face_masked_ignores_forehead_shadow_but_catches_black_and_white_masks():
    from src.core.pose_orientation import PoseOrientationChecker

    # Bare face with dark hair/bangs shadow on upper band (25%-45%) and bright bare skin below (58%-92%) -> False
    bangs_shadow_face = np.zeros((100, 100, 3), dtype=np.uint8)
    bangs_shadow_face[:50, :] = [55, 70, 95]      # shaded forehead/bangs with warm skin hue
    bangs_shadow_face[50:, :] = [145, 170, 205]   # lit bare cheek/chin
    assert PoseOrientationChecker.is_face_masked(bangs_shadow_face) is False

    # True black mask over lower face -> True
    black_mask_face = np.zeros((100, 100, 3), dtype=np.uint8)
    black_mask_face[:50, :] = [145, 170, 205]
    black_mask_face[50:, :] = [20, 20, 25]
    assert PoseOrientationChecker.is_face_masked(black_mask_face) is True

    # True bright white surgical mask over lower face -> True
    white_mask_face = np.zeros((100, 100, 3), dtype=np.uint8)
    white_mask_face[:50, :] = [110, 130, 165]
    white_mask_face[50:, :] = [235, 235, 235]
    assert PoseOrientationChecker.is_face_masked(white_mask_face) is True

    # Full-face monochrome green/blue mask (uniform color across upper & lower bands) -> True
    green_full_mask = np.full((100, 100, 3), [55, 115, 40], dtype=np.uint8)
    assert PoseOrientationChecker.is_face_masked(green_full_mask) is True

    # Neutral grayscale IR human face (A=128, B=128) -> False
    ir_gray_face = np.full((100, 100, 3), [130, 130, 130], dtype=np.uint8)
    assert PoseOrientationChecker.is_face_masked(ir_gray_face) is False


def test_animal_face_disguise_flags_low_score_scrfd_match_with_overlapping_animal():
    from types import SimpleNamespace
    from src.core.entity import FaceDetectionResult
    from src.pipeline.track_context import FaceScanJob, TrackContext, new_identify_stats
    from src.pipeline.video_pipeline import VideoPipeline

    pipeline = VideoPipeline.__new__(VideoPipeline)
    pipeline.camera_code = "CAM-TEST"
    fake_boxes = [_FakeBox([10, 20, 210, 420], conf=0.615, cls_id=16, track_id=1)]
    called = []

    def _call(frame, **kwargs):
        called.append(kwargs)
        return [_FakeResult(fake_boxes)]

    pipeline.human_detector = SimpleNamespace(
        model=_call,
        class_names={0: "person", 16: "dog"},
        device="cpu",
        _precision_kwargs={},
        _imgsz_kwargs={},
    )
    person_bbox = BoundingBox(10, 20, 210, 420, confidence=0.84, class_id=0, class_name="person", object_type="person")
    ctx = TrackContext(stats=new_identify_stats(1000.0))
    job = FaceScanJob(
        track_id=1,
        bbox=person_bbox,
        ctx=ctx,
        in_roi=True,
        roi_label="ROI",
        existing=None,
        is_parent_inherited=False,
        is_reverifying=False,
    )
    frame = np.zeros((480, 320, 3), dtype=np.uint8)

    # Low-score SCRFD false hit on realistic animal mask -> flagged True & cached for 1.0s
    low_face = FaceDetectionResult(bbox=BoundingBox(70, 60, 150, 150), score=0.46)
    assert pipeline._is_animal_face_disguise(frame, job, low_face, 1000.0) is True
    assert pipeline._is_animal_face_disguise(frame, job, low_face, 1000.3) is True
    assert len(called) == 1

    # High-score clear real human face (>= 0.70) skips animal-mask check completely
    clear_face = FaceDetectionResult(bbox=BoundingBox(70, 60, 150, 150), score=0.84)
    assert pipeline._is_animal_face_disguise(frame, job, clear_face, 1002.0) is False
    assert len(called) == 1


def test_animal_mask_on_person_head_merges_and_flags_disguised_person():
    # Close-up webcam scenario: person torso box [4, 333, 487, 589] + animal mask [205, 89, 405, 375] sitting on neck
    boxes = [
        _FakeBox([4, 333, 487, 589], conf=0.72, cls_id=0, track_id=200),
        _FakeBox([205, 89, 405, 375], conf=0.65, cls_id=14, track_id=203),
    ]
    detector = _detector_with(boxes, {0: "person", 14: "bird"})
    parsed = detector._parse_yolo_boxes(boxes, with_track_id=True)
    assert len(parsed) == 1
    tid, pb = parsed[0]
    assert tid == 200
    assert pb.object_type == "person"
    assert pb.has_animal_mask is True
    assert pb.y1 == 89

    engine = FrameAnalysisEngine(after_hour_start="22:00", after_hour_end="06:00", access_grace_period=1.5)
    engine.is_after_hours = lambda *_: False
    t0 = 5000.0
    engine.process_frame([(200, pb)], camera_code="CAM-WEBCAM", is_public_area=False, current_time=t0)
    _, alerts_2s, _ = engine.process_frame([(200, pb)], camera_code="CAM-WEBCAM", is_public_area=False, current_time=t0 + 2.0)
    assert [a.event_type for a in alerts_2s] == ["UNKNOWN_PERSON"]
    _, alerts_45s, _ = engine.process_frame([(200, pb)], camera_code="CAM-WEBCAM", is_public_area=False, current_time=t0 + 4.5)
    assert [a.event_type for a in alerts_45s] == ["DISGUISED_PERSON"]




