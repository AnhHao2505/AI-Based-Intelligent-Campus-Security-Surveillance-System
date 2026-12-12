"""
G4 P1 (edge): nhận ai_profile_version qua campus/edge/config/system, áp NGUYÊN KHỐI, báo lại trong heartbeat và cảnh báo.
"""
import hashlib
import json
from types import SimpleNamespace
from unittest.mock import MagicMock

import pytest

from src.config import Settings, settings
from src.core import ai_profile
from src.core.entity import SecurityAlertEvent
from src.core.frame_analysis_engine import FrameAnalysisEngine
from src.core.human_detector import HumanDetector
from src.integration.edge_agent import EdgeMqttAgent
from src.integration.mqtt_client import SecurityMqttClient
from src.pipeline import model_switcher, runtime_config
from src.pipeline.runtime_config import RUNTIME_FIELDS
from tests.test_animal_and_disguised_person import _FakeBox, _FakeYoloModel


@pytest.fixture(autouse=True)
def _isolated_state():
    saved = {attr: getattr(settings, attr) for attr, _ in RUNTIME_FIELDS.values()}
    saved_night = list(settings.NIGHT_ALLOWED_ACCESS_SOURCES)
    saved_ah = (settings.DEFAULT_AFTER_HOUR_START, settings.DEFAULT_AFTER_HOUR_END)
    ai_profile.reset_for_tests()
    yield
    for attr, val in saved.items():
        setattr(settings, attr, val)
    settings.NIGHT_ALLOWED_ACCESS_SOURCES = saved_night
    settings.DEFAULT_AFTER_HOUR_START, settings.DEFAULT_AFTER_HOUR_END = saved_ah
    ai_profile.reset_for_tests()


def _pipeline():
    engine = FrameAnalysisEngine(after_hour_start="22:00", after_hour_end="06:00")
    return SimpleNamespace(
        analysis_engine=engine,
        human_detector=SimpleNamespace(conf_threshold=0.35),
        face_detector=SimpleNamespace(score_threshold=0.45),
        _suspicious_motion_cooldown=5.0,
        suspicious_motion_min_duration=0.5,
    )


def _agent(workers=None, default_pipe=None):
    mqtt = MagicMock()
    agent = EdgeMqttAgent(
        mqtt_client_wrapper=mqtt,
        storage=MagicMock(),
        active_workers=workers if workers is not None else {},
        default_pipeline_getter=(lambda: default_pipe) if default_pipe is not None else None,
    )
    return agent, mqtt


def _published_status(mqtt):
    topic, payload = mqtt.publish_json.call_args[0][:2]
    assert topic == f"campus/edge/status/{settings.MQTT_CLIENT_ID}"
    return payload


# ----------------------------------------------------------------------
# Áp cấu hình
# ----------------------------------------------------------------------
def test_valid_payload_applies_all_fields_and_sets_version():
    pipe = _pipeline()
    worker = MagicMock()
    worker.pipeline = _pipeline()
    agent, mqtt = _agent({"CAM-X": worker}, pipe)

    agent._handle_system_config({
        "ai_profile_version": 7,
        "face_match_threshold": 0.55,
        "detection_confidence": 0.40,
        "unknown_marker_seconds": 4.5,
        "unauthorized_alert_cooldown": 45,
    })

    assert settings.FACE_MATCH_THRESHOLD == 0.55
    assert settings.UNKNOWN_MARKER_SECONDS == 4.5
    assert pipe.human_detector.conf_threshold == 0.40
    assert worker.pipeline.human_detector.conf_threshold == 0.40
    assert worker.pipeline.analysis_engine.unauthorized_alert_cooldown == 45.0
    assert ai_profile.get_running_profile_version() == 7
    assert ai_profile.get_apply_error() is None
    # Không restart worker khi chỉ đổi tham số
    worker.stop.assert_not_called()


def test_animal_profile_overrides_startup_threshold_without_switching_model(monkeypatch):
    monkeypatch.setenv("ANIMAL_DETECTION_CONFIDENCE", "0.28")
    startup_threshold = Settings(_env_file=None).ANIMAL_DETECTION_CONFIDENCE
    monkeypatch.setattr(runtime_config, "_STARTUP_ANIMAL_DETECTION_CONFIDENCE", startup_threshold)
    monkeypatch.setattr(settings, "ANIMAL_DETECTION_CONFIDENCE", startup_threshold)
    boxes = [_FakeBox([10, 10, 40, 40], conf=0.40, cls_id=1)]
    model = _FakeYoloModel(boxes, {0: "person", 1: "dog"})
    monkeypatch.setattr(HumanDetector, "_load_yolo_model", lambda *_: model)
    detector = HumanDetector(device="cpu", register_info=False)
    pipeline = _pipeline()
    pipeline.human_detector = detector
    worker = MagicMock()
    worker.pipeline = pipeline
    agent, _ = _agent({"CAM-X": worker}, pipeline)
    active = model_switcher.active_model()
    model_spec = {"built_in": True, "class_policies": active["class_policies"]}
    factory = MagicMock()
    monkeypatch.setattr(model_switcher, "_default_detector_factory", factory)

    # Cấu hình cũ thiếu khoá dùng đúng mặc định từ env.
    agent._handle_system_config({"ai_profile_version": 7, "model": model_spec})
    assert detector.animal_conf_threshold == 0.28
    assert len(detector._parse_yolo_boxes(boxes, with_track_id=True)) == 1

    agent._handle_system_config({
        "ai_profile_version": 8,
        "animal_detection_confidence": 0.55,
        "model": model_spec,
    })
    assert ai_profile.get_running_profile_version() == 8
    assert ai_profile.get_apply_error() is None
    assert detector.animal_conf_threshold == 0.55
    assert detector._base_confidence(detector.track_classes) == detector.conf_threshold
    assert detector._parse_yolo_boxes(boxes, with_track_id=True) == []

    agent._handle_system_config({"ai_profile_version": 9, "model": model_spec})
    assert ai_profile.get_running_profile_version() == 9
    assert detector.animal_conf_threshold == 0.28
    assert pipeline.human_detector is detector
    assert detector.model is model
    factory.assert_not_called()
    worker.stop.assert_not_called()


@pytest.mark.parametrize("threshold", [0.24, 0.66])
def test_animal_profile_rejects_out_of_range_threshold(threshold):
    agent, _ = _agent()
    agent._handle_system_config({"ai_profile_version": 7, "animal_detection_confidence": 0.65})
    agent._handle_system_config({"ai_profile_version": 8, "animal_detection_confidence": threshold})
    applied_threshold = settings.ANIMAL_DETECTION_CONFIDENCE
    assert applied_threshold == 0.65
    assert ai_profile.get_running_profile_version() == 7
    assert ai_profile.get_apply_error().startswith("animal_detection_confidence:")


def test_identity_grace_and_hold_reach_engine_while_running():
    pipe = _pipeline()
    agent, _ = _agent({}, pipe)
    engine = pipe.analysis_engine

    agent._handle_system_config({"ai_profile_version": 1, "identity_grace_seconds": 2.5, "identity_hold_seconds": 0.75})

    assert engine.access_grace_period == 2.5
    assert engine.identity_hold_seconds == 0.75
    assert settings.ACCESS_RESOLUTION_GRACE_PERIOD_SECONDS == 2.5
    assert settings.ACCESS_RESOLUTION_HOLD_SECONDS == 0.75


def test_one_bad_key_applies_nothing_and_keeps_old_version():
    pipe = _pipeline()
    agent, mqtt = _agent({}, pipe)
    agent._handle_system_config({"ai_profile_version": 3, "face_match_threshold": 0.52})
    assert ai_profile.get_running_profile_version() == 3

    before = {attr: getattr(settings, attr) for attr, _ in RUNTIME_FIELDS.values()}
    conf_before = pipe.human_detector.conf_threshold
    ah_before = (settings.DEFAULT_AFTER_HOUR_START, settings.DEFAULT_AFTER_HOUR_END)

    agent._handle_system_config({
        "ai_profile_version": 4,
        "face_match_threshold": 0.60,          # hợp lệ
        "unauthorized_alert_cooldown": 90,     # hợp lệ
        "detection_confidence": 9.0,           # sai: ngoài [0.30, 0.65]
        "after_hour_start": "23:30",           # hợp lệ
    })

    assert {attr: getattr(settings, attr) for attr, _ in RUNTIME_FIELDS.values()} == before
    assert pipe.human_detector.conf_threshold == conf_before
    assert (settings.DEFAULT_AFTER_HOUR_START, settings.DEFAULT_AFTER_HOUR_END) == ah_before
    assert pipe.analysis_engine.after_hour_start == "22:00"
    assert ai_profile.get_running_profile_version() == 3
    err = ai_profile.get_apply_error()
    assert err is not None and err.startswith("detection_confidence:")
    # Heartbeat ngay sau lần áp lỗi, mang version cũ + apply_error
    status = _published_status(mqtt)
    assert status["ai_profile_version"] == 3
    assert status["apply_error"] == err


@pytest.mark.parametrize("payload, key", [
    ({"ai_profile_version": "abc"}, "ai_profile_version"),
    ({"ai_profile_version": -1}, "ai_profile_version"),
    ({"ai_profile_version": True}, "ai_profile_version"),
    ({"ai_profile_version": 2, "unknown_marker_seconds": 0}, "unknown_marker_seconds"),
    ({"ai_profile_version": 2, "after_hour_start": "25:99"}, "after_hour_start"),
    ({"ai_profile_version": 2, "after_hour_start": "22:00", "after_hour_end": "22:00"}, "after_hour_end"),
    ({"ai_profile_version": 2, "night_allowed_access_sources": ["BOGUS"]}, "night_allowed_access_sources"),
])
def test_invalid_key_is_rejected_with_key_name(payload, key):
    agent, _ = _agent({}, _pipeline())
    agent._handle_system_config({"ai_profile_version": 1})
    face_before = settings.FACE_MATCH_THRESHOLD

    agent._handle_system_config(dict(payload, face_match_threshold=0.51))

    assert settings.FACE_MATCH_THRESHOLD == face_before
    assert ai_profile.get_running_profile_version() == 1
    assert ai_profile.get_apply_error().startswith(f"{key}:")


def test_payload_without_version_still_applies_and_version_is_none():
    pipe = _pipeline()
    agent, mqtt = _agent({}, pipe)
    agent._handle_system_config({"ai_profile_version": 5})
    assert ai_profile.get_running_profile_version() == 5

    agent._handle_system_config({"face_match_threshold": 0.58})   # backend cũ: không có ai_profile_version

    assert settings.FACE_MATCH_THRESHOLD == 0.58
    assert ai_profile.get_running_profile_version() is None
    assert ai_profile.get_apply_error() is None
    assert _published_status(mqtt)["ai_profile_version"] is None


def test_successful_apply_clears_previous_apply_error():
    agent, _ = _agent({}, _pipeline())
    agent._handle_system_config({"ai_profile_version": 1, "face_confidence": 99})
    assert ai_profile.get_apply_error() is not None

    agent._handle_system_config({"ai_profile_version": 2, "face_confidence": 0.5})

    assert ai_profile.get_apply_error() is None
    assert ai_profile.get_running_profile_version() == 2


# ----------------------------------------------------------------------
# Heartbeat
# ----------------------------------------------------------------------
def test_heartbeat_sent_immediately_after_each_apply_success_and_error():
    agent, mqtt = _agent({}, _pipeline())

    agent._handle_system_config({"ai_profile_version": 1, "face_match_threshold": 0.55})
    assert mqtt.publish_json.call_count == 1
    ok_status = _published_status(mqtt)
    assert ok_status["ai_profile_version"] == 1 and ok_status["apply_error"] is None

    agent._handle_system_config({"ai_profile_version": 2, "face_match_threshold": 5})
    assert mqtt.publish_json.call_count == 2
    err_status = _published_status(mqtt)
    assert err_status["ai_profile_version"] == 1
    assert err_status["apply_error"].startswith("face_match_threshold:")


def test_heartbeat_has_all_new_keys_and_model_sha256_matches_file(tmp_path):
    model = tmp_path / "yolo-test.pt"
    model.write_bytes(b"fake-weights-" * 1000)
    ai_profile.register_model(str(model))
    ai_profile.set_profile_state(9, None)
    agent, _ = _agent({})

    status = agent.collect_edge_status("ONLINE")

    assert status["version"] == "1.0.0"              # phiên bản ứng dụng giữ nguyên
    assert status["ai_profile_version"] == 9
    assert status["apply_error"] is None
    assert set(status["model"]) == {"name", "sha256", "format", "ultralytics_version"}
    assert status["model"]["name"] == "yolo-test"
    assert status["model"]["format"] == "pt"
    assert status["model"]["sha256"] == hashlib.sha256(model.read_bytes()).hexdigest()
    import ultralytics
    assert status["model"]["ultralytics_version"] == ultralytics.__version__
    json.dumps(status)                                 # phải serialize được để publish


def test_model_format_onnx_and_hash_computed_once(tmp_path, monkeypatch):
    model = tmp_path / "det.onnx"
    model.write_bytes(b"onnx-bytes")
    calls = []
    real = ai_profile._sha256_of
    monkeypatch.setattr(ai_profile, "_sha256_of", lambda p: calls.append(p) or real(p))

    ai_profile.register_model(str(model))
    ai_profile.register_model(str(model))
    for _ in range(3):
        info = ai_profile.get_model_info()

    assert info["format"] == "onnx" and info["name"] == "det"
    assert info["sha256"] == hashlib.sha256(b"onnx-bytes").hexdigest()
    assert len(calls) == 1


def test_heartbeat_before_any_model_loaded_has_null_model_fields():
    agent, _ = _agent({})
    model = agent.collect_edge_status("ONLINE")["model"]
    assert model["name"] is None and model["sha256"] is None and model["format"] is None


# ----------------------------------------------------------------------
# Cảnh báo
# ----------------------------------------------------------------------
def test_alert_event_carries_running_profile_version():
    ai_profile.set_profile_state(12, None)
    assert SecurityAlertEvent(camera_code="CAM-1").to_dict()["ai_profile_version"] == 12


def test_alert_version_is_the_one_at_detection_time():
    ai_profile.set_profile_state(1, None)
    event = SecurityAlertEvent(camera_code="CAM-1")
    ai_profile.set_profile_state(2, None)          # cấu hình đổi sau khi phát hiện
    assert event.to_dict()["ai_profile_version"] == 1
    assert SecurityAlertEvent(camera_code="CAM-1").to_dict()["ai_profile_version"] == 2


def test_alert_version_null_when_backend_never_sent_version():
    assert SecurityAlertEvent(camera_code="CAM-1").to_dict()["ai_profile_version"] is None


def test_alert_payload_sent_to_outbox_contains_ai_profile_version():
    ai_profile.set_profile_state(21, None)
    outbox = MagicMock()
    client = SecurityMqttClient(outbox=outbox, start_flusher=False)
    try:
        client.send_alert(SecurityAlertEvent(event_id="evt-g4", camera_code="CAM-1", event_type="UNKNOWN_PERSON"))
    finally:
        client.close()

    event_id, _topic, body = outbox.enqueue.call_args[0]
    assert event_id == "evt-g4"
    assert json.loads(body)["ai_profile_version"] == 21


def test_human_detector_registers_model_info_on_load(tmp_path, monkeypatch):
    from src.core import human_detector as hd_module
    model = tmp_path / "yolo-stub.pt"
    model.write_bytes(b"stub-weights")
    monkeypatch.setattr(hd_module, "YOLO", lambda path: SimpleNamespace(path=path, names={3: "person"}))
    monkeypatch.setattr(hd_module, "resolve_yolo_model_and_device", lambda p, d, explicit_cpu_requested=False: (p, "cpu"))
    monkeypatch.setattr(hd_module, "allocate_worker_device", lambda d: ("cpu", None))

    hd_module.HumanDetector(model_path=str(model), device="cpu")

    info = ai_profile.get_model_info()
    assert info["name"] == "yolo-stub" and info["format"] == "pt"
    assert info["sha256"] == hashlib.sha256(b"stub-weights").hexdigest()
