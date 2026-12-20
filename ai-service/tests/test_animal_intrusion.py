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


def test_visualizer_renders_animal_state():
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
    out = FrameVisualizer.draw_tracked_persons(frame, [p_animal])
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


# ---------------------------------------------------------------------------
# V185: công tắc ANIMAL_INTRUSION theo camera
# ---------------------------------------------------------------------------

def _run_twice(engine, track_id, bbox, camera_code, is_public_area, t0, dt):
    engine.process_frame([(track_id, bbox)], camera_code=camera_code, is_public_area=is_public_area, current_time=t0)
    _, alerts, _ = engine.process_frame(
        [(track_id, bbox)], camera_code=camera_code, is_public_area=is_public_area, current_time=t0 + dt
    )
    return alerts


def test_parse_animal_switch():
    from src.core.alert_gate import AlertGate
    from src.pipeline.detection_settings import DetectionSettings, parse_detection_settings

    d, errors = parse_detection_settings({"animal_alert_enabled": False})
    assert errors == []
    assert d.alert_gate() == AlertGate(animal=False)
    # Backend cũ chưa gửi khoá -> bật như trước V185
    d_old, _ = parse_detection_settings({"day_enabled": True})
    assert d_old.animal_alert_enabled
    assert DetectionSettings().animal_alert_enabled


def test_animal_alert_disabled_for_camera_draws_but_does_not_alert():
    from src.core.alert_gate import AlertGate

    engine = FrameAnalysisEngine(after_hour_start="22:00", after_hour_end="06:00")
    engine.alert_gate = AlertGate(animal=False)
    dog = BoundingBox(x1=100, y1=100, x2=180, y2=160, confidence=0.8, class_id=16, class_name="dog", object_type="animal")
    assert _run_twice(engine, 10, dog, "CAM-A", False, 1000.0, 0.5) == []
    assert engine.active_tracks[10].security_display_state == "ANIMAL"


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


def test_animal_head_on_person_merges_into_person_box():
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
    assert pb.y1 == 89

    engine = FrameAnalysisEngine(after_hour_start="22:00", after_hour_end="06:00", access_grace_period=1.5)
    engine.is_after_hours = lambda *_: False
    t0 = 5000.0
    engine.process_frame([(200, pb)], camera_code="CAM-WEBCAM", is_public_area=False, current_time=t0)
    _, alerts_2s, _ = engine.process_frame([(200, pb)], camera_code="CAM-WEBCAM", is_public_area=False, current_time=t0 + 2.0)
    assert [a.event_type for a in alerts_2s] == ["UNKNOWN_PERSON"]
    _, alerts_45s, _ = engine.process_frame([(200, pb)], camera_code="CAM-WEBCAM", is_public_area=False, current_time=t0 + 4.5)
    # Không còn nâng cấp sang loại khác: người đeo mặt nạ thú vẫn chỉ là người lạ, đã báo một lần
    assert alerts_45s == []


def _dog_box():
    return BoundingBox(x1=100, y1=100, x2=260, y2=220, confidence=0.80, class_id=16, class_name="dog", object_type="animal")


def _hand_as_person_box():
    return BoundingBox(x1=95, y1=90, x2=270, y2=330, confidence=0.46, class_id=0, class_name="person", object_type="person")


def _run(engine, tid, box, t):
    _, alerts, _ = engine.process_frame(
        detected_tracks=[(tid, box)], camera_code="CAM-001", area_name="Phòng Lab", is_public_area=False, current_time=t,
    )
    return alerts


def test_single_person_frame_on_animal_track_does_not_flip_to_unknown():
    # 20/12/2026 CAM-0016 #441: chó trên màn hình điện thoại, 1 frame tay cầm máy bị YOLO gắn "person" 0.46
    # -> trước đây lật ANIMAL -> UNKNOWN ngay và phát UNKNOWN_PERSON
    engine = FrameAnalysisEngine(after_hour_start="22:00", after_hour_end="06:00")
    t0 = 1000.0
    alerts = []
    for i in range(4):
        alerts += _run(engine, 10, _dog_box(), t0 + 0.5 * i)
    assert [a.event_type for a in alerts] == ["ANIMAL_INTRUSION"]

    for i, box in enumerate([_hand_as_person_box(), _dog_box(), _hand_as_person_box(), _hand_as_person_box(), _dog_box()]):
        alerts = _run(engine, 10, box, t0 + 2.0 + 0.5 * i)
        assert all(a.event_type != "UNKNOWN_PERSON" for a in alerts)
        assert engine.active_tracks[10].object_type == "animal"


def test_animal_track_becomes_person_after_three_frames_and_waits_before_unknown():
    # Con vật chỉ thấy 1 frame rồi là người thật. Tắt cảnh báo động vật để thẻ ĐỘNG VẬT (và cooldown 30s theo track
    # của nó) không che mất việc chốt người lạ sau thời gian giữ.
    from src.core.alert_gate import AlertGate

    engine = FrameAnalysisEngine(after_hour_start="22:00", after_hour_end="06:00")
    engine.alert_gate = AlertGate(animal=False)
    t0 = 1000.0
    _run(engine, 10, _dog_box(), t0)
    assert engine.active_tracks[10].object_type == "animal"

    for i in range(1, 3):
        _run(engine, 10, _hand_as_person_box(), t0 + 0.3 * i)
        assert engine.active_tracks[10].object_type == "animal"
    _run(engine, 10, _hand_as_person_box(), t0 + 0.9)
    track = engine.active_tracks[10]
    assert track.object_type == "person"
    assert track.animal_to_person_at == t0 + 0.9

    # Đã qua thời gian chờ nhận diện (1.5s) nhưng còn trong thời gian giữ 3s -> vẫn ĐANG XÁC THỰC
    for k in range(1, 10):
        alerts = _run(engine, 10, _hand_as_person_box(), t0 + 0.9 + 0.3 * k)
        assert all(a.event_type != "UNKNOWN_PERSON" for a in alerts)
        assert track.security_display_state == "VERIFYING"

    # Hết thời gian giữ -> chốt người lạ như bình thường
    later = []
    for k in range(1, 6):
        later += _run(engine, 10, _hand_as_person_box(), t0 + 3.9 + 0.3 * k)
    assert [a.event_type for a in later] == ["UNKNOWN_PERSON"]


def test_per_class_min_conf_filters_each_class_and_lowers_base_conf():
    # Ngưỡng riêng từng lớp (min_conf): YOLO chạy với ngưỡng nhỏ nhất, sau đó lọc lại theo lớp
    boxes = [
        _FakeBox([100, 100, 160, 260], conf=0.85, cls_id=0, track_id=1),   # person
        _FakeBox([200, 200, 240, 240], conf=0.33, cls_id=16, track_id=2),  # dog: < 0.40 riêng -> bỏ
        _FakeBox([300, 200, 340, 240], conf=0.27, cls_id=15, track_id=3),  # cat: >= 0.26 riêng -> giữ
        _FakeBox([400, 200, 440, 240], conf=0.30, cls_id=43, track_id=4),  # knife: >= 0.28 riêng -> giữ (dù < 0.35 chung)
    ]
    policies = {
        "dog": {"action": "ALERT", "min_conf": 0.40},
        "cat": {"action": "ALERT", "min_conf": 0.26},
        "knife": {"action": "ALERT", "min_conf": 0.28},
    }
    detector = _detector_with(boxes, {0: "person", 15: "cat", 16: "dog", 43: "knife"}, policies)
    assert detector.class_policies["dog"] == "ALERT"
    assert detector.class_conf_threshold("dog") == 0.40
    assert detector.class_conf_threshold("bird") == 0.30  # không có ngưỡng riêng -> ngưỡng động vật như cũ

    frame = np.zeros((480, 640, 3), dtype=np.uint8)
    detector.detect_and_track(frame, persist=True)
    assert detector.model.last_track_kwargs["conf"] == 0.26

    parsed = detector._parse_yolo_boxes(boxes, with_track_id=True)
    names = [b.class_name for _, b in parsed]
    assert names == ["person", "knife", "cat"] or sorted(names) == ["cat", "knife", "person"]
    assert "dog" not in names


def test_plain_string_policies_keep_previous_thresholds():
    detector = _detector_with([], {0: "person", 16: "dog", 2: "car"}, {"car": "ALERT"})
    assert detector.class_min_conf == {}
    assert detector.class_conf_threshold("car") == 0.35
    assert detector.class_conf_threshold("dog") == 0.30
