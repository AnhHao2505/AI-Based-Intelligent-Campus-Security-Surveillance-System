"""
G4 P2 + P3 (edge): kiểm / chuyển model tải lên qua RPC, đổi model đang chạy qua khoá "model" của config/system,
chính sách lớp (IGNORE / LOG_ONLY / ALERT).

Test không cần model thật dùng mock (download, tiến trình con, docker). Test đánh dấu requires_model export yolo26n.pt
(MODEL_YOLO_PATH) sang ONNX tạm rồi chạy thật; cần gói onnx trong môi trường.
"""
import hashlib
import json
import os
import subprocess
from types import SimpleNamespace
from unittest.mock import MagicMock, patch

import numpy as np
import pytest

from src.config import settings
from src.core import ai_profile
from src.core.entity import BoundingBox, MotionResult, Point
from src.core.human_detector import DetectedObject, HumanDetector
from src.integration import model_artifacts as ma
from src.integration.edge_agent import EdgeMqttAgent
from src.pipeline import model_switcher
from src.pipeline.runtime_config import RUNTIME_FIELDS
from src.pipeline.video_pipeline import VideoPipeline

OTHER_EDGE = "edge-khac-01"


@pytest.fixture(autouse=True)
def _isolated(tmp_path, monkeypatch):
    saved = {attr: getattr(settings, attr) for attr, _ in RUNTIME_FIELDS.values()}
    monkeypatch.setattr(settings, "MODEL_CACHE_DIR", str(tmp_path / "cache"))
    ai_profile.reset_for_tests()
    model_switcher.reset_for_tests()
    yield
    for attr, val in saved.items():
        setattr(settings, attr, val)
    ai_profile.reset_for_tests()
    model_switcher.reset_for_tests()


def _agent(workers=None, default_pipe=None, storage=None):
    mqtt = MagicMock()
    agent = EdgeMqttAgent(
        mqtt_client_wrapper=mqtt,
        storage=storage if storage is not None else MagicMock(),
        active_workers=workers if workers is not None else {},
        default_pipeline_getter=(lambda: default_pipe) if default_pipe is not None else None,
    )
    return agent, mqtt


class _FakeResp:
    def __init__(self, content: bytes, status: int = 200):
        self.content = content
        self.status_code = status

    def __enter__(self):
        return self

    def __exit__(self, *exc):
        return False

    def iter_content(self, chunk_size=1):
        for i in range(0, len(self.content), 7):
            yield self.content[i:i + 7]


def _serve(monkeypatch, content: bytes, status: int = 200):
    """Backend trả link mới mỗi lần; link tải trả content. Ghi số lần hỏi link."""
    calls = {"url": 0, "get_headers": []}

    def _fetch(model_id):
        calls["url"] += 1
        return f"https://minio.local/ai-models/{model_id}?sig={calls['url']}"

    def _get(url, stream=False, timeout=None, headers=None):
        calls["get_headers"].append(headers)
        return _FakeResp(content, status)

    monkeypatch.setattr(ma, "fetch_download_url", _fetch)
    import requests
    monkeypatch.setattr(requests, "get", _get)
    return calls


def _sha(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def _child_ok(stdout_obj):
    return subprocess.CompletedProcess(args=[], returncode=0, stdout="log\n" + json.dumps(stdout_obj) + "\n", stderr="")


def _reply(mqtt):
    topic, payload = mqtt.publish_json.call_args[0][:2]
    assert topic.startswith("campus/edge/rpc/reply/")
    return payload


def _rpc(agent, action, payload, **extra):
    """Gọi RPC và đợi job model (executor riêng) chạy xong."""
    agent._handle_rpc_request({"correlationId": "c-1", "action": action, "payload": payload, **extra})
    agent._model_executor.shutdown(wait=True)


# ----------------------------------------------------------------------
# 1. VALIDATE_MODEL
# ----------------------------------------------------------------------
VALID_CHILD = {"ok": True, "class_names": ["person", "car", "knife"], "imgsz": [640, 640], "task": "detect",
               "ultralytics_version": "8.4.219", "infer_ms": 12.5}


def test_validate_model_ok_downloads_fresh_link_checks_sha_and_runs_child(monkeypatch):
    content = b"fake-onnx-bytes" * 10
    calls = _serve(monkeypatch, content)
    seen_cmd = {}

    def _run(cmd, **kw):
        seen_cmd["cmd"], seen_cmd["env"] = cmd, kw.get("env")
        return _child_ok(VALID_CHILD)

    monkeypatch.setattr(ma.subprocess, "run", _run)
    agent, mqtt = _agent()
    _rpc(agent, "VALIDATE_MODEL", {"model_id": "m-1", "sha256": _sha(content)})
    _rpc_again_agent, mqtt2 = _agent()
    _rpc(_rpc_again_agent, "validate_model", {"model_id": "m-1", "sha256": _sha(content)})

    reply = _reply(mqtt)
    assert reply["success"] is True
    assert reply["data"]["class_names"] == ["person", "car", "knife"]
    assert reply["data"]["sha256"] == _sha(content)
    assert reply["data"]["edge_id"] == settings.MQTT_CLIENT_ID
    assert {"imgsz", "task", "ultralytics_version", "infer_ms"} <= set(reply["data"])
    assert _reply(mqtt2)["success"] is True
    assert calls["url"] == 2                                  # lấy link mới mỗi lần
    assert all(h is None for h in calls["get_headers"])       # không gửi X-Service-Key tới link presigned
    # Tiến trình con: python -I <script> <file.onnx>, env không có secret
    assert seen_cmd["cmd"][1] == "-I" and seen_cmd["cmd"][-1].endswith(f"{_sha(content)}.onnx")
    assert "INTERNAL_SERVICE_KEY" not in seen_cmd["env"] and "MINIO_SECRET_KEY" not in seen_cmd["env"]


def test_validate_model_child_error_and_timeout(monkeypatch):
    content = b"broken"
    _serve(monkeypatch, content)
    monkeypatch.setattr(ma.subprocess, "run", lambda cmd, **kw: _child_ok({"ok": False, "error": "InvalidGraph: bad"}))
    agent, mqtt = _agent()
    _rpc(agent, "VALIDATE_MODEL", {"model_id": "m-2", "sha256": _sha(content)})
    reply = _reply(mqtt)
    assert reply["success"] is False
    assert reply["errorCode"] == ma.ERR_MODEL_INVALID
    assert "InvalidGraph" in reply["errorMessage"]

    def _timeout(cmd, **kw):
        raise subprocess.TimeoutExpired(cmd, kw.get("timeout"))

    monkeypatch.setattr(ma.subprocess, "run", _timeout)
    agent, mqtt = _agent()
    _rpc(agent, "VALIDATE_MODEL", {"model_id": "m-2", "sha256": _sha(content), "timeout_s": 5})
    reply = _reply(mqtt)
    assert reply["errorCode"] == ma.ERR_MODEL_VALIDATE_TIMEOUT
    assert "5 giây" in reply["errorMessage"]


def test_validate_model_sha256_mismatch_leaves_no_file(monkeypatch):
    _serve(monkeypatch, b"real-content")
    run = MagicMock()
    monkeypatch.setattr(ma.subprocess, "run", run)
    wrong = "0" * 64
    agent, mqtt = _agent()
    _rpc(agent, "VALIDATE_MODEL", {"model_id": "m-3", "sha256": wrong})
    reply = _reply(mqtt)
    assert reply["success"] is False
    assert reply["errorCode"] == ma.ERR_MODEL_SHA256_MISMATCH
    run.assert_not_called()
    assert os.listdir(ma.model_cache_dir()) == []


# ----------------------------------------------------------------------
# 2. CONVERT_MODEL
# ----------------------------------------------------------------------
def test_convert_model_without_docker(monkeypatch):
    monkeypatch.setattr(ma.shutil, "which", lambda name: None)
    agent, mqtt = _agent()
    _rpc(agent, "CONVERT_MODEL", {"model_id": "pt-1", "sha256": "a" * 64})
    reply = _reply(mqtt)
    assert reply["success"] is False
    assert reply["errorCode"] == ma.ERR_MODEL_CONVERT_NO_DOCKER
    assert reply["errorMessage"] == "Edge không có Docker để chuyển .pt"


def test_convert_model_timeout_kills_container(monkeypatch):
    pt = b"pickle-bytes"
    _serve(monkeypatch, pt)
    monkeypatch.setattr(ma.shutil, "which", lambda name: "/usr/bin/docker")
    calls = []

    def _run(cmd, **kw):
        calls.append(cmd)
        if cmd[1] == "run":
            raise subprocess.TimeoutExpired(cmd, kw.get("timeout"))
        return subprocess.CompletedProcess(cmd, 0, "", "")

    monkeypatch.setattr(ma.subprocess, "run", _run)
    agent, mqtt = _agent()
    _rpc(agent, "CONVERT_MODEL", {"model_id": "pt-2", "sha256": _sha(pt), "timeout_s": 3})
    reply = _reply(mqtt)
    assert reply["errorCode"] == ma.ERR_MODEL_CONVERT_TIMEOUT
    name = calls[0][calls[0].index("--name") + 1]
    assert calls[1] == ["/usr/bin/docker", "kill", name]


def test_convert_model_success_uploads_onnx_then_validates(monkeypatch):
    pt = b"pickle-bytes-ok"
    onnx_bytes = b"onnx-graph-bytes"
    _serve(monkeypatch, pt)
    monkeypatch.setattr(ma.shutil, "which", lambda name: "/usr/bin/docker")
    seen = {}

    def _run(cmd, **kw):
        if cmd[1] == "run":
            seen["cmd"], seen["env"] = cmd, kw.get("env")
            vols = [cmd[i + 1] for i, c in enumerate(cmd) if c == "-v"]
            pt_dir = vols[0].split(":")[0]
            out_dir = vols[1].split(":")[0]
            seen["pt_on_disk"] = open(os.path.join(pt_dir, "model.pt"), "rb").read()
            with open(os.path.join(out_dir, "model.onnx"), "wb") as fh:
                fh.write(onnx_bytes)
            with open(os.path.join(out_dir, "metadata.json"), "w") as fh:
                json.dump({"class_names": ["person", "knife"], "torch_version": "2.15.0"}, fh)
            return subprocess.CompletedProcess(cmd, 0, "", "")
        return _child_ok({**VALID_CHILD, "class_names": ["person", "knife"]})

    monkeypatch.setattr(ma.subprocess, "run", _run)
    storage = MagicMock()
    storage.upload_bytes.return_value = True
    agent, mqtt = _agent(storage=storage)
    _rpc(agent, "CONVERT_MODEL", {"model_id": "pt-3", "sha256": _sha(pt)}, target_edge_id=settings.MQTT_CLIENT_ID)

    reply = _reply(mqtt)
    assert reply["success"] is True, reply
    data = reply["data"]
    assert data["onnx_sha256"] == _sha(onnx_bytes)
    assert data["onnx_object_key"] == "pt-3/model.onnx" and data["bucket"] == "ai-models"
    assert data["class_names"] == ["person", "knife"]
    assert data["convert_metadata"]["torch_version"] == "2.15.0"
    storage.upload_bytes.assert_called_once_with("ai-models", "pt-3/model.onnx", onnx_bytes,
                                                 content_type="application/octet-stream")
    cmd = seen["cmd"]
    assert seen["pt_on_disk"] == pt
    for flag in (["--network", "none"], ["--cpus", "2"], ["--memory", "4g"], ["--pull", "never"]):
        i = cmd.index(flag[0])
        assert cmd[i + 1] == flag[1]
    assert any(v.endswith(":/in:ro") for v in cmd)
    assert "-e" not in cmd and "--env" not in cmd and "--env-file" not in cmd
    assert not any(".env" in str(c) for c in cmd)
    assert "INTERNAL_SERVICE_KEY" not in seen["env"]
    # Cache giữ bản ONNX theo sha256
    assert os.path.isfile(ma.cached_model_path(_sha(onnx_bytes)))


# ----------------------------------------------------------------------
# 3. target_edge_id
# ----------------------------------------------------------------------
def test_rpc_for_other_edge_is_ignored(monkeypatch):
    agent, mqtt = _agent()
    run_job = MagicMock()
    monkeypatch.setattr(agent, "_run_model_rpc", run_job)
    agent._handle_rpc_request({"correlationId": "c-9", "action": "VALIDATE_MODEL", "target_edge_id": OTHER_EDGE,
                               "payload": {"model_id": "x", "sha256": "a" * 64}})
    agent._handle_rpc_request({"correlationId": "c-10", "action": "TEST_CONNECTION",
                               "payload": {"target_edge_id": OTHER_EDGE, "host": "10.0.0.1"}})
    agent._model_executor.shutdown(wait=True)
    run_job.assert_not_called()
    mqtt.publish_json.assert_not_called()


# ----------------------------------------------------------------------
# 4. Đổi model qua config/system
# ----------------------------------------------------------------------
class _FakeDetector:
    def __init__(self, path, conf=0.35, policies=None):
        self.model_path = path
        self.conf_threshold = conf
        self.device = "cpu"
        self.analysis_fps = 10.0
        self.class_policies = dict(policies or {})
        self.reset_calls = 0
        self.detect_calls = 0

    def detect(self, frame):
        self.detect_calls += 1
        return []

    def reset_tracker(self):
        self.reset_calls += 1

    def set_analysis_fps(self, fps):
        self.analysis_fps = fps

    def set_class_policies(self, policies):
        self.class_policies = dict(policies)


def _bare_pipeline(detector):
    """VideoPipeline thật (dùng _apply_pending_detector_swap thật) nhưng không dựng model."""
    import threading
    pipe = VideoPipeline.__new__(VideoPipeline)
    pipe.camera_code = "CAM-G4"
    pipe.human_detector = detector
    pipe.analysis_max_fps = 10.0
    pipe._detector_swap_lock = threading.Lock()
    pipe._pending_detector = None
    pipe._logged_object_keys = set()
    pipe._suspicious_object_label = None
    pipe._suspicious_motion_start_time = None
    pipe._last_suspicious_candidate_time = None
    pipe._suspicious_pending_since = None
    pipe._suspicious_region_boxes = []
    pipe._suspicious_best_area = 0.0
    pipe._suspicious_best_frame = None
    pipe._suspicious_best_boxes = []
    pipe.analysis_engine = SimpleNamespace(after_hour_start="22:00", after_hour_end="06:00")
    pipe.face_detector = SimpleNamespace(score_threshold=0.45)
    return pipe


def _uploaded_spec(sha, policies=None):
    return {"source": "UPLOADED", "id": "m-onnx", "name": "custom-v2", "sha256": sha, "format": "onnx",
            "class_policies": policies or {}}


def test_switch_model_success_pipeline_uses_new_detector_and_heartbeat_reports_new_sha(monkeypatch, tmp_path):
    onnx = tmp_path / "custom.onnx"
    onnx.write_bytes(b"onnx-model-v2")
    sha = _sha(onnx.read_bytes())
    monkeypatch.setattr(ma, "ensure_cached_onnx", lambda model_id, s: str(onnx))
    created = []

    def _factory(path, pipe, policies):
        det = _FakeDetector(path, conf=pipe.human_detector.conf_threshold, policies=policies)
        created.append(det)
        return det

    monkeypatch.setattr(model_switcher, "_default_detector_factory", _factory)
    old = _FakeDetector("yolo26n.pt")
    default_pipe = _bare_pipeline(old)
    worker = SimpleNamespace(pipeline=_bare_pipeline(_FakeDetector("yolo26n.pt")), is_running=True)
    agent, mqtt = _agent({"CAM-G4": worker}, default_pipe)

    agent._handle_system_config({"ai_profile_version": 9, "face_match_threshold": 0.58,
                                 "model": _uploaded_spec(sha, {"knife": "ALERT"})})

    assert ai_profile.get_running_profile_version() == 9 and ai_profile.get_apply_error() is None
    assert settings.FACE_MATCH_THRESHOLD == 0.58
    assert len(created) == 2 and all(d.detect_calls == 1 for d in created)    # chạy thử trước khi đổi
    # Chưa thay ngay: chờ ranh giới frame
    assert default_pipe.human_detector is old
    default_pipe._apply_pending_detector_swap()
    assert default_pipe.human_detector is created[0]
    assert created[0].reset_calls == 1 and created[0].class_policies == {"knife": "ALERT"}
    status = mqtt.publish_json.call_args[0][1]
    assert status["model"]["sha256"] == sha and status["model"]["format"] == "onnx"
    assert status["ai_profile_version"] == 9
    # Pipeline tạo sau khi đổi dùng model mới
    assert model_switcher.active_detector_kwargs() == {"model_path": str(onnx), "class_policies": {"knife": "ALERT"}}

    # Gửi lại cùng sha (retained khi kết nối lại): không nạp lại
    agent._handle_system_config({"ai_profile_version": 9, "model": _uploaded_spec(sha, {"knife": "ALERT"})})
    assert len(created) == 2


def test_switch_model_load_failure_keeps_old_model_version_and_other_keys(monkeypatch, tmp_path):
    onnx = tmp_path / "bad.onnx"
    onnx.write_bytes(b"bad")
    monkeypatch.setattr(ma, "ensure_cached_onnx", lambda model_id, s: str(onnx))

    def _factory(path, pipe, policies):
        raise RuntimeError("ONNXRuntimeError: invalid graph")

    monkeypatch.setattr(model_switcher, "_default_detector_factory", _factory)
    ai_profile.set_profile_state(3, None)
    ai_profile.register_model(__file__)                     # "model cũ" đang báo trong heartbeat
    before = ai_profile.get_model_info()["sha256"]
    old = _FakeDetector("yolo26n.pt")
    pipe = _bare_pipeline(old)
    agent, mqtt = _agent({}, pipe)
    threshold_before = settings.FACE_MATCH_THRESHOLD

    agent._handle_system_config({"ai_profile_version": 4, "face_match_threshold": 0.61,
                                 "model": _uploaded_spec(_sha(b"bad"))})

    assert ai_profile.get_running_profile_version() == 3
    assert ai_profile.get_apply_error().startswith("model: ")
    assert "invalid graph" in ai_profile.get_apply_error()
    assert settings.FACE_MATCH_THRESHOLD == threshold_before  # nguyên khối: không áp khoá nào
    pipe._apply_pending_detector_swap()
    assert pipe.human_detector is old
    status = mqtt.publish_json.call_args[0][1]
    assert status["apply_error"].startswith("model: ") and status["model"]["sha256"] == before


def test_switch_model_sha256_mismatch_is_apply_error(monkeypatch):
    _serve(monkeypatch, b"tampered")
    ai_profile.set_profile_state(5, None)
    pipe = _bare_pipeline(_FakeDetector("yolo26n.pt"))
    agent, _ = _agent({}, pipe)
    agent._handle_system_config({"ai_profile_version": 6, "model": _uploaded_spec("b" * 64)})
    assert ai_profile.get_running_profile_version() == 5
    assert ai_profile.get_apply_error().startswith("model: sha256 không khớp")


def test_model_key_rejects_pt_format_and_bad_policy():
    ai_profile.set_profile_state(1, None)
    agent, _ = _agent({}, _bare_pipeline(_FakeDetector("yolo26n.pt")))
    agent._handle_system_config({"ai_profile_version": 2, "model": {**_uploaded_spec("c" * 64), "format": "pt"}})
    assert ai_profile.get_running_profile_version() == 1
    assert "ONNX" in ai_profile.get_apply_error()
    agent._handle_system_config({"ai_profile_version": 2, "model": _uploaded_spec("c" * 64, {"car": "BLOCK"})})
    assert "class_policies" in ai_profile.get_apply_error()


def test_no_model_key_or_built_in_keeps_current_model(monkeypatch):
    factory = MagicMock()
    monkeypatch.setattr(model_switcher, "_default_detector_factory", factory)
    old = _FakeDetector("yolo26n.pt")
    pipe = _bare_pipeline(old)
    agent, _ = _agent({}, pipe)
    agent._handle_system_config({"ai_profile_version": 1})
    agent._handle_system_config({"ai_profile_version": 2, "model": {"source": "BUILT_IN"}})
    factory.assert_not_called()
    assert pipe._pending_detector is None and pipe.human_detector is old
    assert ai_profile.get_running_profile_version() == 2
    # BUILT_IN + chính sách lớp: đổi chính sách, không nạp lại model
    agent._handle_system_config({"ai_profile_version": 3, "model": {"source": "BUILT_IN",
                                                                    "class_policies": [{"class_name": "dog", "policy": "LOG_ONLY"}]}})
    factory.assert_not_called()
    assert old.class_policies == {"dog": "LOG_ONLY"}


# ----------------------------------------------------------------------
# 5. Chính sách lớp
# ----------------------------------------------------------------------
class _T:
    """Tensor giả có .cpu().numpy()."""

    def __init__(self, arr):
        self._arr = np.array(arr, dtype=float)

    def cpu(self):
        return self

    def numpy(self):
        return self._arr

    def __getitem__(self, i):
        return _T(self._arr[i])


def _box(xyxy, cls, tid, conf=0.8):
    return SimpleNamespace(xyxy=_T([xyxy]), conf=_T([conf]), id=_T([tid]), cls=_T([cls]))


def _detector_with(names, boxes, policies):
    det = HumanDetector.__new__(HumanDetector)
    det.model = MagicMock()
    det.model.names = names
    det.model.track.return_value = [SimpleNamespace(boxes=boxes)]
    det.model.predictor = None
    det.conf_threshold = 0.35
    det.tracker_config = "bytetrack.yaml"
    det.device = "cpu"
    det._precision_kwargs = {}
    det.track_buffer = 20
    det._init_class_map(policies)
    return det


def test_human_detector_passes_person_plus_non_ignore_classes_and_splits_objects():
    names = {0: "person", 1: "knife", 2: "dog", 3: "car"}
    boxes = [_box([10, 10, 60, 160], 0, 1), _box([200, 200, 260, 240], 1, 2), _box([300, 300, 360, 340], 3, 3)]
    det = _detector_with(names, boxes, {"knife": "ALERT", "dog": "IGNORE", "car": "LOG_ONLY", "person": "IGNORE"})

    persons = det.detect_and_track(np.zeros((480, 640, 3), dtype=np.uint8))

    assert det.model.track.call_args.kwargs["classes"] == [0, 1, 3]   # dog IGNORE không đưa vào YOLO
    assert [tid for tid, _ in persons] == [1]
    assert [(o.class_name, o.policy) for o in det.last_objects] == [("knife", "ALERT"), ("car", "LOG_ONLY")]


def test_human_detector_without_policies_keeps_person_only():
    det = _detector_with({0: "person", 1: "knife"}, [_box([10, 10, 60, 160], 0, 1)], None)
    det.detect_and_track(np.zeros((480, 640, 3), dtype=np.uint8))
    assert det.model.track.call_args.kwargs["classes"] == [0]
    assert det.last_objects == []


def test_human_detector_rejects_model_without_person():
    with pytest.raises(ValueError):
        _detector_with({0: "car", 1: "dog"}, [], None)


ROI = [Point(50, 50), Point(600, 50), Point(600, 450), Point(50, 450)]
KNIFE = BoundingBox(200, 200, 260, 240, confidence=0.8)


def _policy_pipeline():
    from test_phase3_public_corridor_ai import _make_mocked_pipeline
    pipe = _make_mocked_pipeline("CAM-G4-CLS", is_public=False)
    pipe.roi_polygon = ROI
    pipe.io_executor = MagicMock()
    pipe.io_executor._shutdown = False
    pipe.suspicious_motion_min_duration = 0.5
    pipe.suspicious_motion_confirm_seconds = 1.0
    pipe._suspicious_motion_cooldown = 30.0
    # Không có chuyển động MOG2 trong ROI: chỉ vật thể ALERT là bằng chứng
    pipe.motion_detector.detect = MagicMock(return_value=MotionResult(
        has_motion=True, has_motion_full=True, has_motion_roi=False, motion_area=0, motion_boxes=[]))
    pipe.human_detector = MagicMock()
    pipe.human_detector.detect_and_track = MagicMock(return_value=[])
    return pipe


def _run_objects(pipe, objects, steps=(0.0, 0.3, 0.6, 1.0, 1.4, 1.8)):
    from test_phase3_public_corridor_ai import _ts
    t0 = _ts(14)
    alerts = []
    for dt in steps:
        pipe.human_detector.last_objects = list(objects)
        _, _, out = pipe.process_frame(np.full((480, 640, 3), 10, dtype=np.uint8), current_time=t0 + dt)
        alerts += [a for a in out if a.event_type == "SUSPICIOUS_MOVING_OBJECT"]
    return alerts


@pytest.fixture
def _motion_settings(monkeypatch):
    monkeypatch.setattr(settings, "SUSPICIOUS_MOTION_ENABLED", True)
    monkeypatch.setattr(settings, "SUSPICIOUS_MOTION_CONFIRM_SECONDS", 1.0)
    with patch("src.pipeline.video_pipeline.incident_recording_manager"):
        yield


def test_alert_class_raises_suspicious_moving_object_after_confirm(_motion_settings):
    pipe = _policy_pipeline()
    alerts = _run_objects(pipe, [DetectedObject("knife", "ALERT", 7, KNIFE)])
    assert len(alerts) == 1
    assert "Phát hiện knife" in alerts[0].details
    # Cooldown hiện có: tiếp tục thấy dao trong 30 s không phát thêm
    more = _run_objects(pipe, [DetectedObject("knife", "ALERT", 7, KNIFE)], steps=(2.2, 2.6, 3.0, 3.4, 3.8))
    assert more == []


def test_log_only_and_ignored_classes_do_not_alert(_motion_settings, caplog):
    pipe = _policy_pipeline()
    with caplog.at_level("INFO"):
        alerts = _run_objects(pipe, [DetectedObject("car", "LOG_ONLY", 4, KNIFE)])
    assert alerts == []
    assert sum("LOG_ONLY: thấy 'car'" in r.getMessage() for r in caplog.records) == 1   # một lần cho mỗi track
    pipe = _policy_pipeline()
    assert _run_objects(pipe, []) == []   # IGNORE: detector không trả vật thể


# ----------------------------------------------------------------------
# 6. Model thật (yolo26n.pt -> ONNX tạm)
# ----------------------------------------------------------------------
@pytest.fixture(scope="module")
def real_onnx(tmp_path_factory):
    pytest.importorskip("onnx")
    pt_path = os.path.expanduser(os.environ.get("MODEL_YOLO_PATH", settings.MODEL_YOLO_PATH))
    if not os.path.isfile(pt_path):
        pytest.skip(f"Không có {pt_path}")
    from ultralytics import YOLO
    import shutil
    work = tmp_path_factory.mktemp("onnx-export")
    local_pt = work / "yolo26n.pt"
    shutil.copyfile(pt_path, local_pt)
    # Model gốc (BUILT_IN) của chính repo, không phải file người dùng tải lên
    exported = YOLO(str(local_pt)).export(format="onnx", imgsz=640, dynamic=False, simplify=False, device="cpu")
    return str(exported)


@pytest.mark.requires_model
def test_real_validate_child_reads_classes_and_imgsz(real_onnx):
    result = ma.validate_onnx_in_subprocess(real_onnx, timeout_s=180)
    assert result["class_names"][0] == "person" and len(result["class_names"]) == 80
    assert result["imgsz"] == [640, 640] and result["task"] == "detect" and result["has_person_class"] is True
    assert result["infer_ms"] > 0 and result["ultralytics_version"]


@pytest.mark.requires_model
def test_real_switch_to_onnx_detector(real_onnx, monkeypatch):
    sha = ma.sha256_file(real_onnx)
    monkeypatch.setattr(ma, "ensure_cached_onnx", lambda model_id, s: real_onnx)
    old = _FakeDetector("yolo26n.pt")
    pipe = _bare_pipeline(old)
    agent, mqtt = _agent({}, pipe)
    agent._handle_system_config({"ai_profile_version": 11, "model": _uploaded_spec(sha, {"car": "ALERT"})})
    assert ai_profile.get_apply_error() is None, ai_profile.get_apply_error()
    pipe._apply_pending_detector_swap()
    det = pipe.human_detector
    assert isinstance(det, HumanDetector) and det.model_path == real_onnx and det.device == "cpu"
    assert det.track_classes == [0, 2]                      # person + car (COCO id 2)
    det.detect_and_track(np.zeros((480, 640, 3), dtype=np.uint8))
    assert mqtt.publish_json.call_args[0][1]["model"]["sha256"] == sha
