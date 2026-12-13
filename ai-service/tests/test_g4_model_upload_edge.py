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

    def _fetch(model_id, *, deadline=None):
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
def _validate_payload(model_id, sha, fmt="onnx"):
    """Như AiModelService.buildRpcPayload(VALIDATE_MODEL)."""
    return {"target_edge_id": settings.MQTT_CLIENT_ID, "model_id": model_id, "sha256": sha, "timeout_s": 300,
            "object_key": f"{sha}.{fmt}", "format": fmt, "required_task": "detect", "required_class": "person"}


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
    _rpc(agent, "VALIDATE_MODEL", _validate_payload("m-1", _sha(content)))
    # Kiểm lại model đang chạy: cùng model, reply giống hệt (Backend tự quyết)
    _rpc_again_agent, mqtt2 = _agent()
    _rpc(_rpc_again_agent, "VALIDATE_MODEL", _validate_payload("m-1", _sha(content)))

    reply = _reply(mqtt)
    assert reply["success"] is True
    # Đúng tên trường Backend đọc (AiModelService.onValidated): imgsz là SỐ NGUYÊN
    assert reply["data"] == {"edge_id": settings.MQTT_CLIENT_ID, "task": "detect",
                             "class_names": ["person", "car", "knife"], "imgsz": 640, "infer_ms": 12.5,
                             "ultralytics_version": "8.4.219", "sha256": _sha(content)}
    assert _reply(mqtt2)["data"] == reply["data"]
    assert calls["url"] == 2                                  # lấy link mới mỗi lần
    assert all(h is None for h in calls["get_headers"])       # không gửi X-Service-Key tới link presigned
    # Tiến trình con: python -I <script> <file.onnx>, env không có secret
    assert seen_cmd["cmd"][1] == "-I" and seen_cmd["cmd"][-1].endswith(f"{_sha(content)}.onnx")
    assert "INTERNAL_SERVICE_KEY" not in seen_cmd["env"] and "MINIO_SECRET_KEY" not in seen_cmd["env"]



def test_validate_model_rejects_non_square_imgsz_and_keeps_square(monkeypatch):
    content = b"fake-onnx-graph"
    _serve(monkeypatch, content)
    payload = _validate_payload("m-imgsz", _sha(content))
    for imgsz, expected in (([320, 640], None), ([320, 320], 320)):
        child = _child_ok({**VALID_CHILD, "imgsz": imgsz})
        monkeypatch.setattr(ma.subprocess, "run", lambda *args, **kwargs: child)
        agent, mqtt = _agent()
        _rpc(agent, "VALIDATE_MODEL", payload)
        reply = _reply(mqtt)
        if expected is None:
            assert reply["success"] is False
            assert reply["errorCode"] == "ERR_MODEL_LOAD"
            assert reply["errorMessage"] == "non-square imgsz is not supported"
        else:
            assert reply["success"] is True
            assert reply["data"]["imgsz"] == expected


def test_validate_model_child_error_and_timeout(monkeypatch):
    content = b"broken"
    _serve(monkeypatch, content)
    monkeypatch.setattr(ma.subprocess, "run", lambda cmd, **kw: _child_ok({"ok": False, "error": "InvalidGraph: bad"}))
    agent, mqtt = _agent()
    _rpc(agent, "VALIDATE_MODEL", _validate_payload("m-2", _sha(content)))
    reply = _reply(mqtt)
    assert reply["success"] is False
    assert reply["errorCode"] == ma.ERR_MODEL_INVALID
    assert "InvalidGraph" in reply["errorMessage"]
    assert reply["data"] == {"edge_id": settings.MQTT_CLIENT_ID}

    seen_timeout = []

    def _timeout(cmd, **kw):
        seen_timeout.append(kw.get("timeout"))
        raise subprocess.TimeoutExpired(cmd, kw.get("timeout"))

    monkeypatch.setattr(ma.subprocess, "run", _timeout)
    agent, mqtt = _agent()
    _rpc(agent, "VALIDATE_MODEL", {**_validate_payload("m-2", _sha(content)), "timeout_s": 5})
    reply = _reply(mqtt)
    assert reply["errorCode"] == ma.ERR_MODEL_VALIDATE_TIMEOUT
    assert "giây" in reply["errorMessage"]
    assert 4.0 < seen_timeout[0] <= 5.0                       # timeout_s của lệnh, không phải env dự phòng (120)


def test_validate_model_rejects_pt_format_without_downloading(monkeypatch):
    calls = _serve(monkeypatch, b"x")
    agent, mqtt = _agent()
    _rpc(agent, "VALIDATE_MODEL", _validate_payload("m-pt", "d" * 64, fmt="pt"))
    reply = _reply(mqtt)
    assert reply["success"] is False and reply["errorCode"] == ma.ERR_MODEL_BAD_REQUEST
    assert calls["url"] == 0


def test_validate_model_sha256_mismatch_leaves_no_file(monkeypatch):
    _serve(monkeypatch, b"real-content")
    run = MagicMock()
    monkeypatch.setattr(ma.subprocess, "run", run)
    wrong = "0" * 64
    agent, mqtt = _agent()
    _rpc(agent, "VALIDATE_MODEL", _validate_payload("m-3", wrong))
    reply = _reply(mqtt)
    assert reply["success"] is False
    assert reply["errorCode"] == ma.ERR_MODEL_SHA256_MISMATCH
    run.assert_not_called()
    assert os.listdir(ma.model_cache_dir()) == []


# ----------------------------------------------------------------------
# 2. CONVERT_MODEL
# ----------------------------------------------------------------------
def _convert_payload(model_id, sha, corr="c-1"):
    """Như AiModelService.buildRpcPayload(CONVERT_MODEL)."""
    return {"target_edge_id": settings.MQTT_CLIENT_ID, "model_id": model_id, "sha256": sha, "timeout_s": 300,
            "source_object_key": f"{sha}.pt", "source_format": "pt",
            "output_object_key": f"converted/{model_id}/{corr}.onnx"}



def test_model_rpc_timeout_skips_expired_jobs_and_caps_http_phases(monkeypatch):
    from src.integration import edge_agent
    import requests

    content = b"model-fixture"
    clock = [100.0]
    fake_time = SimpleNamespace(time=lambda: clock[0], monotonic=lambda: clock[0])
    monkeypatch.setattr(edge_agent, "time", fake_time)
    monkeypatch.setattr(ma, "time", fake_time)
    monkeypatch.setattr(ma, "find_docker", lambda: "/usr/bin/docker")
    seen = []

    def signed_url(method, url, **kwargs):
        seen.append(("sign-" + method, kwargs["timeout"]))
        clock[0] += 1
        return SimpleNamespace(status_code=200, json=lambda: {"data": {
            "url": "https://minio.local/mock",
            "object_key": "converted/m/c-1.onnx",
        }})

    def get(url, *, stream, timeout):
        seen.append(("download", timeout))
        return _FakeResp(content)

    def put(url, *, data, timeout):
        seen.append(("upload", timeout))
        return SimpleNamespace(status_code=200)

    def run(cmd, **kwargs):
        if cmd[1] == "run":
            mount = [cmd[i + 1] for i, arg in enumerate(cmd) if arg == "-v"][1]
            with open(os.path.join(mount.removesuffix(":/out"), "model.onnx"), "wb") as output:
                output.write(b"converted-model-fixture")
            return subprocess.CompletedProcess(cmd, 0, "", "")
        return _child_ok(VALID_CHILD)

    monkeypatch.setattr("src.utils.http_client.get_http_session", lambda: SimpleNamespace(request=signed_url))
    monkeypatch.setattr(requests, "get", get)
    monkeypatch.setattr(requests, "put", put)
    monkeypatch.setattr(ma.subprocess, "run", run)
    cases = (
        ("VALIDATE_MODEL", _validate_payload("m", _sha(content))),
        ("CONVERT_MODEL", _convert_payload("m", _sha(content))),
    )
    expired = []
    for action, payload in cases:
        agent, mqtt = _agent()
        agent._run_model_rpc("c-1", action, {**payload, "timeout_s": 1}, "campus/edge/rpc/reply/c-1", 98)
        reply = _reply(mqtt)
        expired.append((reply["success"], reply.get("errorCode")))

    assert (expired, seen) == ([(False, "ERR_MODEL_TIMEOUT")] * 2, [])

    for action, payload in cases:
        agent, mqtt = _agent()
        _rpc(agent, action, {**payload, "timeout_s": 4})
        assert _reply(mqtt)["success"] is True
    assert seen == [
        ("sign-GET", 4.0), ("download", (3.0, 3.0)),
        ("sign-GET", 4.0), ("download", (3.0, 3.0)),
        ("sign-POST", 3.0), ("upload", (2.0, 2.0)),
    ]

    seen.clear()
    agent, mqtt = _agent()
    _rpc(agent, "VALIDATE_MODEL", dict(cases[0][1]))
    assert _reply(mqtt)["success"] is True
    assert seen == [("sign-GET", 10.0), ("download", (10.0, 60.0))]


def test_convert_model_without_docker(monkeypatch):
    monkeypatch.setattr(ma.shutil, "which", lambda name: None)
    agent, mqtt = _agent()
    _rpc(agent, "CONVERT_MODEL", _convert_payload("pt-1", "a" * 64))
    reply = _reply(mqtt)
    assert reply["success"] is False
    assert reply["errorCode"] == ma.ERR_MODEL_CONVERT_NO_DOCKER
    assert reply["errorMessage"] == "Edge không có Docker để chuyển .pt"


def test_convert_model_timeout_kills_container(monkeypatch):
    pt = b"pickle-bytes"
    _serve(monkeypatch, pt)
    monkeypatch.setattr(ma.shutil, "which", lambda name: "/usr/bin/docker")
    calls = []
    run_timeouts = []

    def _run(cmd, **kw):
        calls.append(cmd)
        if cmd[1] == "run":
            run_timeouts.append(kw.get("timeout"))
            raise subprocess.TimeoutExpired(cmd, kw.get("timeout"))
        return subprocess.CompletedProcess(cmd, 0, "", "")

    monkeypatch.setattr(ma.subprocess, "run", _run)
    agent, mqtt = _agent()
    _rpc(agent, "CONVERT_MODEL", {**_convert_payload("pt-2", _sha(pt)), "timeout_s": 3})
    reply = _reply(mqtt)
    assert reply["errorCode"] == ma.ERR_MODEL_CONVERT_TIMEOUT
    assert reply["data"] == {"edge_id": settings.MQTT_CLIENT_ID}
    name = calls[0][calls[0].index("--name") + 1]
    assert calls[1] == ["/usr/bin/docker", "kill", name]
    # Hạn container theo timeout_s của lệnh (3 s, chừa 10% để tải lên), không theo env dự phòng (600 s)
    assert 2.0 < run_timeouts[0] <= 2.7


def test_convert_model_success_puts_onnx_via_signed_url(monkeypatch):
    pt = b"pickle-bytes-ok"
    onnx_bytes = b"onnx-graph-bytes"
    _serve(monkeypatch, pt)
    monkeypatch.setattr(ma.shutil, "which", lambda name: "/usr/bin/docker")
    seen = {"puts": []}

    def _run(cmd, **kw):
        assert cmd[1] == "run", "CONVERT không chạy kiểm ONNX (Backend gửi VALIDATE_MODEL riêng)"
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

    def _upload_url(model_id, corr, *, deadline=None):
        seen["upload_url_args"] = (model_id, corr)
        return {"model_id": model_id, "object_key": f"converted/{model_id}/{corr}.onnx", "format": "onnx",
                "url": "https://minio.local/put?sig=1", "expires_in_seconds": 300}

    import requests

    def _put(url, data=None, timeout=None, headers=None):
        seen["puts"].append((url, data.read(), headers))
        return SimpleNamespace(status_code=200)

    monkeypatch.setattr(ma.subprocess, "run", _run)
    monkeypatch.setattr(ma, "fetch_converted_upload_url", _upload_url)
    monkeypatch.setattr(requests, "put", _put)
    storage = MagicMock()
    agent, mqtt = _agent(storage=storage)
    _rpc(agent, "CONVERT_MODEL", _convert_payload("pt-3", _sha(pt)))

    reply = _reply(mqtt)
    assert reply["success"] is True, reply
    # Đúng tên trường Backend đọc (AiModelService.onConverted)
    assert reply["data"] == {"edge_id": settings.MQTT_CLIENT_ID, "object_key": "converted/pt-3/c-1.onnx",
                             "sha256": _sha(onnx_bytes), "size_bytes": len(onnx_bytes)}
    assert seen["upload_url_args"] == ("pt-3", "c-1")       # correlation_id của lệnh
    assert seen["puts"] == [("https://minio.local/put?sig=1", onnx_bytes, None)]   # không gửi X-Service-Key
    storage.upload_bytes.assert_not_called()                 # không dùng tài khoản MinIO để ghi
    cmd = seen["cmd"]
    assert seen["pt_on_disk"] == pt
    for flag in (["--network", "none"], ["--cpus", "2"], ["--memory", "4g"], ["--pull", "never"],
                 ["--cap-drop", "ALL"]):
        i = cmd.index(flag[0])
        assert cmd[i + 1] == flag[1]
    assert "--read-only" in cmd and "--user" in cmd
    assert any(v.endswith(":/in:ro") for v in cmd)
    assert "-e" not in cmd and "--env" not in cmd and "--env-file" not in cmd
    assert not any(".env" in str(c) for c in cmd)
    assert "INTERNAL_SERVICE_KEY" not in seen["env"]
    # Cache giữ bản ONNX theo sha256
    assert os.path.isfile(ma.cached_model_path(_sha(onnx_bytes)))



def test_convert_model_rejects_symlink_outputs_before_reading_or_uploading(monkeypatch, tmp_path):
    from pathlib import Path
    import requests

    content = b"source-fixture"
    _serve(monkeypatch, content)
    monkeypatch.setattr(ma, "find_docker", lambda: "/usr/bin/docker")
    fixtures = {"model.onnx": b"plain output fixture", "metadata.json": b"{}"}
    for name, data in fixtures.items():
        (tmp_path / name).write_bytes(data)

    observed = []
    for unsafe_name in (*fixtures, "out"):
        def run(cmd, **kwargs):
            mount = [cmd[i + 1] for i, arg in enumerate(cmd) if arg == "-v"][1]
            out_dir = Path(mount.removesuffix(":/out"))
            if unsafe_name == "out":
                out_dir.rmdir()
                out_dir.symlink_to(tmp_path, target_is_directory=True)
            else:
                for name, data in fixtures.items():
                    path = out_dir / name
                    if name == unsafe_name:
                        target = out_dir / f"fixture-{name}"
                        target.write_bytes(data)
                        path.symlink_to(target)
                    else:
                        path.write_bytes(data)
            return subprocess.CompletedProcess(cmd, 0, "", "")

        opened = MagicMock(wraps=open)
        signed_url = MagicMock(return_value={
            "url": "https://minio.local/mock",
            "object_key": "converted/m/c-1.onnx",
        })
        put = MagicMock(return_value=SimpleNamespace(status_code=200))
        monkeypatch.setattr(ma, "open", opened, raising=False)
        monkeypatch.setattr(ma.subprocess, "run", run)
        monkeypatch.setattr(ma, "fetch_converted_upload_url", signed_url)
        monkeypatch.setattr(requests, "put", put)
        agent, mqtt = _agent()
        _rpc(agent, "CONVERT_MODEL", _convert_payload("m", _sha(content)))
        reply = _reply(mqtt)
        reads = [Path(call.args[0]).name for call in opened.call_args_list if call.args[1] in ("r", "rb")]
        observed.append((reply["success"], reply.get("errorCode"), reads, signed_url.called, put.called))

    assert observed == [(False, "ERR_MODEL_CONVERT", [], False, False)] * 3


def test_convert_model_upload_url_refused_is_error(monkeypatch):
    pt = b"pickle"
    _serve(monkeypatch, pt)
    monkeypatch.setattr(ma.shutil, "which", lambda name: "/usr/bin/docker")

    def _run(cmd, **kw):
        out_dir = [cmd[i + 1] for i, c in enumerate(cmd) if c == "-v"][1].split(":")[0]
        open(os.path.join(out_dir, "model.onnx"), "wb").write(b"onnx")
        return subprocess.CompletedProcess(cmd, 0, "", "")

    def _refuse(model_id, corr, *, deadline=None):
        raise ma.ModelJobError(ma.ERR_MODEL_UPLOAD, "Backend trả HTTP 409 khi lấy link tải lên bản .onnx")

    monkeypatch.setattr(ma.subprocess, "run", _run)
    monkeypatch.setattr(ma, "fetch_converted_upload_url", _refuse)
    agent, mqtt = _agent()
    _rpc(agent, "CONVERT_MODEL", _convert_payload("pt-4", _sha(pt)))
    reply = _reply(mqtt)
    assert reply["success"] is False and reply["errorCode"] == ma.ERR_MODEL_UPLOAD
    assert reply["data"] == {"edge_id": settings.MQTT_CLIENT_ID}


def test_error_codes_follow_contract_doc():
    """docs/ai-model-rpc-contract.md §7 (nhánh backend feat/g4-model-upload)."""
    assert (ma.ERR_MODEL_DOWNLOAD, ma.ERR_MODEL_SHA256_MISMATCH, ma.ERR_MODEL_INVALID, ma.ERR_MODEL_CONVERT_FAILED,
            ma.ERR_MODEL_CONVERT_NO_DOCKER, ma.ERR_MODEL_UPLOAD, ma.ERR_MODEL_VALIDATE_TIMEOUT,
            ma.ERR_MODEL_CONVERT_TIMEOUT) == (
        "ERR_MODEL_DOWNLOAD", "ERR_MODEL_SHA_MISMATCH", "ERR_MODEL_LOAD", "ERR_MODEL_CONVERT",
        "ERR_MODEL_CONVERT", "ERR_MODEL_UPLOAD", "ERR_MODEL_TIMEOUT", "ERR_MODEL_TIMEOUT")


def test_backend_signed_url_calls_internal_api_with_service_key(monkeypatch):
    seen = []

    def _request(method, url, params=None, headers=None, timeout=None):
        seen.append((method, url, params, set(headers or {})))
        body = {"data": {"model_id": "m", "object_key": "k", "url": "https://signed", "expires_in_seconds": 300}}
        return SimpleNamespace(status_code=200, json=lambda: body)

    monkeypatch.setattr(settings, "BACKEND_API_URL", "http://be:8080")
    with patch("src.utils.http_client.get_http_session", return_value=SimpleNamespace(request=_request)):
        assert ma.fetch_download_url("m-9") == "https://signed"
        assert ma.fetch_converted_upload_url("m-9", "corr-1")["url"] == "https://signed"
    assert seen[0][:3] == ("GET", "http://be:8080/api/internal/ai-models/m-9/download-url", None)
    assert seen[1][:3] == ("POST", "http://be:8080/api/internal/ai-models/m-9/converted-upload-url",
                           {"correlation_id": "corr-1"})
    assert all("X-Service-Key" in h for *_, h in seen)


# ----------------------------------------------------------------------
# 3. target_edge_id
# ----------------------------------------------------------------------
def test_rpc_for_other_edge_is_ignored(monkeypatch):
    agent, mqtt = _agent()
    run_job = MagicMock()
    monkeypatch.setattr(agent, "_run_model_rpc", run_job)
    agent._handle_rpc_request({"correlationId": "c-9", "action": "VALIDATE_MODEL",
                               "payload": {**_validate_payload("x", "a" * 64), "target_edge_id": OTHER_EDGE}})
    agent._handle_rpc_request({"correlationId": "c-10", "action": "TEST_CONNECTION",
                               "payload": {"target_edge_id": OTHER_EDGE, "host": "10.0.0.1"}})
    agent._model_executor.shutdown(wait=True)
    run_job.assert_not_called()
    mqtt.publish_json.assert_not_called()



def test_model_rpc_requires_payload_target_and_reports_internal_error(monkeypatch):
    agent, mqtt = _agent()
    submit = MagicMock()
    monkeypatch.setattr(agent._model_executor, "submit", submit)
    for action in ("VALIDATE_MODEL", "CONVERT_MODEL"):
        for target in ({}, {"target_edge_id": None}, {"target_edge_id": ""}):
            agent._handle_rpc_request({
                "correlationId": "c-no-target",
                "action": action,
                "target_edge_id": settings.MQTT_CLIENT_ID,
                "payload": {"model_id": "m", **target},
            })
    mqtt.publish_json.assert_not_called()

    fail = MagicMock(side_effect=RuntimeError("unexpected model worker error"))
    monkeypatch.setattr(agent, "_rpc_validate_model", fail)
    agent._run_model_rpc("c-error", "VALIDATE_MODEL", {}, "campus/edge/rpc/reply/c-error", 0)
    reply = _reply(mqtt)
    assert (submit.call_count, reply["success"], reply["errorCode"], reply.get("data")) == (
        0, False, "ERR_EDGE_INTERNAL", {"edge_id": settings.MQTT_CLIENT_ID},
    )
    assert reply["correlationId"] == "c-error"
    assert reply["errorMessage"] == "unexpected model worker error"


# ----------------------------------------------------------------------
# 4. Đổi model qua config/system
# ----------------------------------------------------------------------
class _FakeDetector:
    def __init__(self, path, conf=0.35, policies=None, imgsz=None):
        self.model_path = path
        self.imgsz = imgsz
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
    pipe._object_alert_episodes = {}
    pipe._object_alert_last_time = {}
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


def _policy_list(policies):
    """class_policies đúng dạng Backend (AiProfileService.validateClassPolicies): person luôn EVALUATE_ACCESS."""
    return [{"class_name": "person", "action": "EVALUATE_ACCESS"}] + [
        {"class_name": name, "action": action} for name, action in (policies or {}).items()]


def _uploaded_spec(sha, policies=None):
    """Khối model như AiProfileService.modelPayloadOf (model đã tải lên)."""
    return {"id": "m-onnx", "name": "custom-v2", "sha256": sha, "format": "onnx", "built_in": False, "imgsz": 640,
            "class_policies": _policy_list(policies)}


def _built_in_spec(policies=None, sha=None):
    """Khối model của model dựng sẵn: format pt, sha256 có thể null."""
    return {"id": "m-builtin", "name": "yolo26n", "sha256": sha, "format": "pt", "built_in": True, "imgsz": 640,
            "class_policies": _policy_list(policies)}


def test_switch_model_success_pipeline_uses_new_detector_and_heartbeat_reports_new_sha(monkeypatch, tmp_path):
    onnx = tmp_path / "custom.onnx"
    onnx.write_bytes(b"onnx-model-v2")
    sha = _sha(onnx.read_bytes())
    monkeypatch.setattr(ma, "ensure_cached_onnx", lambda model_id, s: str(onnx))
    created = []

    def _factory(path, pipe, policies, imgsz=None):
        det = _FakeDetector(path, conf=pipe.human_detector.conf_threshold, policies=policies, imgsz=imgsz)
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
    # Pipeline ảnh lẻ thay ngay trong commit, pipeline luồng thay ở ranh giới frame.
    assert default_pipe.human_detector is created[0]
    status = mqtt.publish_json.call_args[0][1]
    assert status["ai_profile_version"] == 9 and status["model"]["sha256"] != sha
    assert created[0].reset_calls == 1 and created[0].class_policies == {"knife": "ALERT"}
    assert ai_profile.get_model_info()["sha256"] != sha        # worker chưa thay
    worker.pipeline._apply_pending_detector_swap()
    status = mqtt.publish_json.call_args[0][1]                 # heartbeat gửi ngay khi pipeline cuối thay xong
    assert status["model"]["sha256"] == sha and status["model"]["format"] == "onnx"
    assert status["ai_profile_version"] == 9
    # Pipeline tạo sau khi đổi dùng model mới
    assert model_switcher.active_detector_kwargs() == {"model_path": str(onnx), "class_policies": {"knife": "ALERT"},
                                                       "imgsz": 640}

    # Gửi lại cùng sha (retained khi kết nối lại): không nạp lại
    agent._handle_system_config({"ai_profile_version": 9, "model": _uploaded_spec(sha, {"knife": "ALERT"})})
    assert len(created) == 2


def test_switch_model_load_failure_keeps_old_model_version_and_other_keys(monkeypatch, tmp_path):
    onnx = tmp_path / "bad.onnx"
    onnx.write_bytes(b"bad")
    monkeypatch.setattr(ma, "ensure_cached_onnx", lambda model_id, s: str(onnx))

    def _factory(path, pipe, policies, imgsz=None):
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
    bad_person = {**_uploaded_spec("c" * 64), "class_policies": [{"class_name": "person", "action": "ALERT"}]}
    agent._handle_system_config({"ai_profile_version": 2, "model": bad_person})
    assert "EVALUATE_ACCESS" in ai_profile.get_apply_error()


def test_onnx_model_without_sha256_rejects_whole_config(monkeypatch):
    factory = MagicMock()
    monkeypatch.setattr(model_switcher, "_default_detector_factory", factory)
    ai_profile.set_profile_state(7, None)
    threshold_before = settings.FACE_MATCH_THRESHOLD
    agent, _ = _agent({}, _bare_pipeline(_FakeDetector("yolo26n.pt")))
    agent._handle_system_config({"ai_profile_version": 8, "face_match_threshold": 0.6,
                                 "model": {**_uploaded_spec("e" * 64), "sha256": None}})
    assert ai_profile.get_running_profile_version() == 7
    assert ai_profile.get_apply_error().startswith("model: sha256 không hợp lệ")
    assert settings.FACE_MATCH_THRESHOLD == threshold_before
    factory.assert_not_called()


def test_built_in_model_block_applies_without_error(monkeypatch):
    """Backend gửi khối model trong MỌI lần cấu hình; model dựng sẵn (pt, sha null) phải áp được như cũ."""
    factory = MagicMock()
    monkeypatch.setattr(model_switcher, "_default_detector_factory", factory)
    old = _FakeDetector("yolo26n.pt")
    pipe = _bare_pipeline(old)
    agent, mqtt = _agent({}, pipe)
    agent._handle_system_config({"ai_profile_version": 4, "face_match_threshold": 0.57, "model": _built_in_spec()})
    assert ai_profile.get_running_profile_version() == 4 and ai_profile.get_apply_error() is None
    assert settings.FACE_MATCH_THRESHOLD == 0.57
    assert mqtt.publish_json.call_args[0][1]["apply_error"] is None
    # sha256 của model dựng sẵn có giá trị, chính sách lạ: vẫn không lỗi (mục sai bỏ qua), không nạp lại
    agent._handle_system_config({"ai_profile_version": 5, "model": {
        **_built_in_spec({"dog": "LOG_ONLY"}, sha="f" * 64),
        "class_policies": _policy_list({"dog": "LOG_ONLY"}) + [{"class_name": "cat", "action": "WHATEVER"}]}})
    assert ai_profile.get_running_profile_version() == 5 and ai_profile.get_apply_error() is None
    factory.assert_not_called()
    assert pipe.human_detector is old and old.class_policies == {"dog": "LOG_ONLY"}


def test_no_model_key_or_built_in_keeps_current_model(monkeypatch):
    factory = MagicMock()
    monkeypatch.setattr(model_switcher, "_default_detector_factory", factory)
    old = _FakeDetector("yolo26n.pt")
    pipe = _bare_pipeline(old)
    agent, _ = _agent({}, pipe)
    agent._handle_system_config({"ai_profile_version": 1})
    agent._handle_system_config({"ai_profile_version": 2, "model": _built_in_spec()})
    factory.assert_not_called()
    assert pipe._pending_detector is None and pipe.human_detector is old
    assert ai_profile.get_running_profile_version() == 2
    # BUILT_IN + chính sách lớp: đổi chính sách, không nạp lại model
    agent._handle_system_config({"ai_profile_version": 3, "model": _built_in_spec({"dog": "LOG_ONLY"})})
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
    det.animal_conf_threshold = 0.25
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


def test_e1_uploaded_model_imgsz_used_for_track_predict_and_warmup(monkeypatch, tmp_path):
    """E1: model tải lên dùng model.imgsz cho track / predict / chạy thử; model dựng sẵn giữ như cũ."""
    onnx = tmp_path / "small.onnx"
    onnx.write_bytes(b"onnx-320")
    sha = _sha(onnx.read_bytes())
    monkeypatch.setattr(ma, "ensure_cached_onnx", lambda model_id, s: str(onnx))
    seen = []

    class _SizedDetector(_FakeDetector):
        def detect(self, frame):
            seen.append(frame.shape[:2])
            return []

    monkeypatch.setattr(model_switcher, "_default_detector_factory",
                        lambda path, pipe, policies, imgsz=None: _SizedDetector(path, policies=policies, imgsz=imgsz))
    pipe = _bare_pipeline(_FakeDetector("yolo26n.pt"))
    agent, _ = _agent({}, pipe)
    agent._handle_system_config({"ai_profile_version": 50, "model": {**_uploaded_spec(sha), "imgsz": 320}})
    assert ai_profile.get_apply_error() is None
    assert pipe.human_detector.imgsz == 320 and seen == [(320, 320)]          # chạy thử 320x320
    assert model_switcher.active_detector_kwargs()["imgsz"] == 320               # pipeline tạo sau cũng dùng 320
    # Model dựng sẵn: không truyền imgsz (kể cả khối model có imgsz 640)
    built = []
    monkeypatch.setattr(model_switcher, "_default_detector_factory",
                        lambda path, pipe, policies, **kw: built.append(kw) or _FakeDetector(path, policies=policies))
    agent._handle_system_config({"ai_profile_version": 51, "model": _built_in_spec()})
    assert built == [{}] and "imgsz" not in model_switcher.active_detector_kwargs()
    # Khối model tải lên có imgsz sai -> từ chối cả bộ
    agent._handle_system_config({"ai_profile_version": 52, "model": {**_uploaded_spec(sha), "imgsz": "640"}})
    assert ai_profile.get_apply_error().startswith("model: imgsz không hợp lệ")


def test_e1_human_detector_passes_imgsz_only_when_set():
    det = _detector_with({0: "person"}, [_box([10, 10, 60, 160], 0, 1)], None)
    det.model.return_value = [SimpleNamespace(boxes=[])]
    det.detect_and_track(np.zeros((480, 640, 3), dtype=np.uint8))
    det.detect(np.zeros((480, 640, 3), dtype=np.uint8))
    assert "imgsz" not in det.model.track.call_args.kwargs and "imgsz" not in det.model.call_args.kwargs
    det.imgsz, det._imgsz_kwargs = 320, {"imgsz": 320}
    det.detect_and_track(np.zeros((480, 640, 3), dtype=np.uint8))
    det.detect(np.zeros((480, 640, 3), dtype=np.uint8))
    assert det.model.track.call_args.kwargs["imgsz"] == 320 and det.model.call_args.kwargs["imgsz"] == 320


def test_missing_policy_defaults_to_alert_for_animals_and_ignore_for_other_classes():
    names = {0: "person", 1: "knife", 2: "dog", 3: "car"}
    # YOLO vẫn trả hộp car (vd. model không lọc theo classes): edge vẫn bỏ qua
    boxes = [
        _box([10, 10, 60, 160], 0, 1),
        _box([200, 200, 260, 240], 1, 2),
        _box([310, 310, 360, 340], 2, 3),
        _box([300, 300, 360, 340], 3, 4),
    ]
    det = _detector_with(names, boxes, {"knife": "ALERT"})
    tracks = det.detect_and_track(np.zeros((480, 640, 3), dtype=np.uint8))
    assert det.model.track.call_args.kwargs["classes"] == [0, 1, 2]
    assert det.policy_for_class_id(2) == "ALERT" and det.policy_for_class_id(3) == "IGNORE"
    assert [(tid, bbox.class_name) for tid, bbox in tracks] == [(1, "person"), (3, "dog")]
    assert [(o.class_name, o.policy) for o in det.last_objects] == [("knife", "ALERT"), ("dog", "ALERT")]
    # Khi cập nhật profile chỉ có person, dog trở về mặc định ALERT.
    spec, err = model_switcher.parse_model_spec(_uploaded_spec("a" * 64))
    assert err is None and spec["class_policies"] == {}
    det.set_class_policies(spec["class_policies"])
    assert det.track_classes == [0, 2]


def test_reordered_model_finds_person_and_dog_by_name():
    boxes = [
        _box([10, 10, 60, 160], 4, 1),
        _box([200, 200, 224, 218], 0, 2, conf=0.28),
        _box([300, 300, 360, 400], 16, 3),
    ]
    det = _detector_with({0: " Dog ", 4: "PERSON", 16: "car"}, boxes, {"DOG": "ALERT"})
    det.model.return_value = [SimpleNamespace(boxes=boxes)]
    frame = np.zeros((480, 640, 3), dtype=np.uint8)
    for detect, model_call in ((det.detect, det.model), (det.detect_and_track, det.model.track)):
        tracks = detect(frame)
        assert model_call.call_args.kwargs["classes"] == [4, 0]
        assert [(b.class_id, b.class_name, b.object_type) for _, b in tracks] == [
            (4, "person", "person"), (0, "dog", "animal"),
        ]
    assert [(o.class_name, o.policy, o.track_id) for o in det.last_objects] == [("dog", "ALERT", 2)]

    det.set_class_policies({"dog": "LOG_ONLY"})
    assert [(tid, b.class_name) for tid, b in det.detect_and_track(frame)] == [(1, "person")]
    assert [(o.class_name, o.policy) for o in det.last_objects] == [("dog", "LOG_ONLY")]
    assert [b.class_name for _, b in det.detect(frame)] == ["person"]


@pytest.mark.parametrize("names", [{0: "car", 1: "dog"}, {}])
def test_human_detector_rejects_model_without_person(names):
    with pytest.raises(ValueError, match="person"):
        _detector_with(names, [], None)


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
        alerts += [a for a in out if a.event_type in ("SUSPICIOUS_MOVING_OBJECT", "ANIMAL_INTRUSION")]
    return alerts


@pytest.fixture
def _motion_settings(monkeypatch):
    monkeypatch.setattr(settings, "SUSPICIOUS_MOTION_ENABLED", True)
    monkeypatch.setattr(settings, "SUSPICIOUS_MOTION_CONFIRM_SECONDS", 1.0)
    with patch("src.pipeline.video_pipeline.incident_recording_manager"):
        yield


def test_alert_class_raises_suspicious_moving_object_after_confirm(_motion_settings):
    pipe = _policy_pipeline()
    pipe.human_detector = _detector_with(
        {0: "knife", 4: "person"}, [_box([200, 200, 260, 240], 0, 7)], {"knife": "ALERT"}
    )
    alerts = _run_objects(pipe, [])
    assert [a.event_type for a in alerts] == ["SUSPICIOUS_MOVING_OBJECT"]
    assert "Phát hiện knife" in alerts[0].details
    # Cooldown hiện có: tiếp tục thấy dao trong 30 s không phát thêm
    more = _run_objects(pipe, [], steps=(2.2, 2.6, 3.0, 3.4, 3.8))
    assert more == []


def test_dog_alert_uses_animal_intrusion_payload_and_cooldown(_motion_settings):
    pipe = _policy_pipeline()
    pipe.human_detector = _detector_with(
        {0: "dog", 4: "person"}, [_box([300, 260, 380, 330], 0, 3, conf=0.77)], {"dog": "ALERT"}
    )

    assert _run_objects(pipe, [], steps=(0.0,)) == []
    alerts = _run_objects(pipe, [], steps=(0.3, 0.6, 1.0, 1.4, 1.8, 2.2))
    assert [a.event_type for a in alerts] == ["ANIMAL_INTRUSION"]
    alert = alerts[0]
    assert (alert.track_id, alert.confidence) == (3, pytest.approx(0.77))
    assert alert.details == "[ANIMAL_INTRUSION] Phát hiện động vật xâm nhập khu vực\nVị trí: Phòng Server"
    assert alert.location is not None
    assert pipe._last_yolo_track_count == 1
    pipe.face_detector.detect_best_face_in_crop.assert_not_called()


def test_log_only_and_ignored_classes_do_not_alert(_motion_settings, caplog):
    pipe = _policy_pipeline()
    with caplog.at_level("INFO"):
        alerts = _run_objects(pipe, [DetectedObject("car", "LOG_ONLY", 4, KNIFE)])
    assert alerts == []
    assert sum("LOG_ONLY: thấy 'car'" in r.getMessage() for r in caplog.records) == 1   # một lần cho mỗi track
    pipe = _policy_pipeline()
    assert _run_objects(pipe, []) == []   # IGNORE: detector không trả vật thể


DOG = BoundingBox(300, 260, 380, 330, confidence=0.77)


def test_alert_class_follows_camera_suspicious_motion_switch(_motion_settings, monkeypatch):
    """
    Cổng cảnh báo: lớp ALERT (knife) phát SUSPICIOUS_MOVING_OBJECT nên theo công tắc chuyển động lạ của camera.
    Camera bật -> cảnh báo (qua chờ xác nhận) dù 3 loại cảnh báo người đều tắt và cờ .env tắt; camera tắt -> không.
    """
    from src.pipeline.detection_settings import DetectionSettings
    monkeypatch.setattr(settings, "SUSPICIOUS_MOTION_ENABLED", False)
    pipe = _policy_pipeline()
    pipe.apply_detection_settings(DetectionSettings(
        suspicious_motion_enabled=True, unknown_alert_enabled=False, unauthorized_alert_enabled=False,
        intrusion_alert_enabled=False, from_backend=True))
    early = _run_objects(pipe, [DetectedObject("knife", "ALERT", 3, KNIFE)], steps=(0.0, 0.3, 0.6))
    assert early == []                                       # chưa đủ min_duration + confirm
    alerts = _run_objects(pipe, [DetectedObject("knife", "ALERT", 3, KNIFE)], steps=(1.0, 1.4, 1.8))
    assert len(alerts) == 1 and "Phát hiện knife" in alerts[0].details

    off = _policy_pipeline()
    off.apply_detection_settings(DetectionSettings(suspicious_motion_enabled=False, from_backend=True))
    assert off._suspicious_motion_enabled() is False
    assert _run_objects(off, [DetectedObject("knife", "ALERT", 3, KNIFE)], steps=(0.0, 0.3, 0.6, 1.0, 1.4, 1.8)) == []


def test_alert_class_not_suppressed_by_person_next_to_it(_motion_settings):
    pipe = _policy_pipeline()
    person = BoundingBox(250, 150, 330, 400, confidence=0.9)     # đứng sát con dao, trong ROI
    pipe.human_detector.detect_and_track = MagicMock(return_value=[(11, person)])
    alerts = _run_objects(pipe, [DetectedObject("knife", "ALERT", 3, KNIFE)])
    assert len(alerts) == 1 and "Phát hiện knife" in alerts[0].details


def test_alert_class_cancelled_when_object_disappears_before_confirm(_motion_settings):
    pipe = _policy_pipeline()
    assert _run_objects(pipe, [DetectedObject("knife", "ALERT", 3, KNIFE)], steps=(0.0, 0.3, 0.6)) == []
    assert _run_objects(pipe, [], steps=(1.4, 1.8, 2.2, 2.6)) == []


def test_alert_class_not_counted_while_camera_sleeps(_motion_settings):
    """Camera tắt ban ngày (day_enabled=false, 14:00): không chạy YOLO, không tính lớp ALERT."""
    from src.pipeline.detection_settings import DetectionSettings
    pipe = _policy_pipeline()
    pipe.apply_detection_settings(DetectionSettings(day_enabled=False, night_enabled=True, from_backend=True))
    assert _run_objects(pipe, [DetectedObject("knife", "ALERT", 3, KNIFE)]) == []
    pipe.human_detector.detect_and_track.assert_not_called()
    assert pipe._object_alert_episodes == {}


def test_alert_class_not_counted_on_motion_gated_frames(_motion_settings):
    """Khung bị motion-gate (IDLE, không chuyển động) không chạy YOLO: đợt đang chờ xác nhận không được phát từ khung đó."""
    pipe = _policy_pipeline()
    knife = [DetectedObject("knife", "ALERT", 3, KNIFE)]
    assert _run_objects(pipe, knife, steps=(0.0, 0.3, 0.6)) == []      # đủ min_duration -> đang chờ xác nhận
    assert pipe._object_alert_episodes["knife"]["pending_since"] is not None
    calls = pipe.human_detector.detect_and_track.call_count
    pipe.motion_detector.detect = MagicMock(return_value=MotionResult(
        has_motion=False, has_motion_full=False, has_motion_roi=False, motion_area=0, motion_boxes=[]))
    pipe.state_machine.reset()
    pipe._last_heartbeat_time = None
    assert _run_objects(pipe, knife, steps=(1.0, 1.4, 1.8, 2.2)) == []  # quá hạn xác nhận nhưng YOLO không chạy
    assert pipe.human_detector.detect_and_track.call_count == calls


class _TrackingFakeDetector(_FakeDetector):
    def __init__(self, *a, **kw):
        super().__init__(*a, **kw)
        self.track_calls = 0
        self.last_objects = []

    def detect_and_track(self, frame, persist=True):
        self.track_calls += 1
        return []


def test_switch_model_while_camera_sleeps_uses_new_model_on_wake(monkeypatch, tmp_path, _motion_settings):
    """Đổi model lúc camera ngủ: heartbeat báo sha mới ngay; detector mới thay ở frame kế (trước _apply_schedule);
    thức dậy chạy model mới, không nạp lại."""
    from test_phase3_public_corridor_ai import _ts
    from src.pipeline.detection_settings import DetectionSettings
    onnx = tmp_path / "night.onnx"
    onnx.write_bytes(b"onnx-night")
    sha = _sha(onnx.read_bytes())
    monkeypatch.setattr(ma, "ensure_cached_onnx", lambda model_id, s: str(onnx))
    created = []

    def _factory(path, pipe, policies, imgsz=None):
        det = _TrackingFakeDetector(path, policies=policies, imgsz=imgsz)
        created.append(det)
        return det

    monkeypatch.setattr(model_switcher, "_default_detector_factory", _factory)
    pipe = _policy_pipeline()
    pipe.apply_detection_settings(DetectionSettings(day_enabled=False, night_enabled=True, from_backend=True))
    frame = np.full((480, 640, 3), 10, dtype=np.uint8)
    pipe.process_frame(frame, current_time=_ts(14))                       # ngủ ban ngày
    assert pipe._is_daytime_sleeping is True

    agent, mqtt = _agent({pipe.camera_code: SimpleNamespace(pipeline=pipe, is_running=True)})   # camera luồng
    agent._handle_system_config({"ai_profile_version": 40, "model": _uploaded_spec(sha)})
    status = mqtt.publish_json.call_args[0][1]
    assert status["ai_profile_version"] == 40 and status["model"]["sha256"] != sha    # PA3: chưa thay thật
    assert len(created) == 1

    pipe.process_frame(frame, current_time=_ts(14) + 1)                   # vẫn ngủ: (a) thay ngay, không chạy YOLO
    assert pipe.human_detector is created[0] and created[0].reset_calls == 1 and created[0].track_calls == 0
    assert mqtt.publish_json.call_args[0][1]["model"]["sha256"] == sha     # heartbeat báo sha mới ngay khi thay

    pipe.apply_detection_settings(DetectionSettings(day_enabled=True, night_enabled=True, from_backend=True))
    pipe.process_frame(frame, current_time=_ts(14) + 2)                   # thức dậy
    assert created[0].track_calls == 1 and len(created) == 1               # chạy model mới, không nạp lại


# ----------------------------------------------------------------------
# 5a. PA3: thay model ở khung trống người
# ----------------------------------------------------------------------
PERSON = BoundingBox(250, 150, 330, 400, confidence=0.9)


def _pa3_setup(monkeypatch, tmp_path, max_wait):
    from test_phase3_public_corridor_ai import _ts
    monkeypatch.setattr(settings, "AI_MODEL_SWAP_MAX_WAIT_SECONDS", max_wait)
    onnx = tmp_path / "pa3.onnx"
    onnx.write_bytes(b"onnx-pa3")
    sha = _sha(onnx.read_bytes())
    monkeypatch.setattr(ma, "ensure_cached_onnx", lambda model_id, s: str(onnx))
    created = []

    def _factory(path, pipe, policies, imgsz=None):
        det = _TrackingFakeDetector(path, policies=policies, imgsz=imgsz)
        created.append(det)
        return det

    monkeypatch.setattr(model_switcher, "_default_detector_factory", _factory)
    pipe = _policy_pipeline()
    clock = [1000.0]
    pipe._swap_now = lambda: clock[0]
    agent, mqtt = _agent({pipe.camera_code: SimpleNamespace(pipeline=pipe, is_running=True)})   # camera luồng
    frame = np.full((480, 640, 3), 10, dtype=np.uint8)
    t0 = _ts(14)
    return pipe, agent, mqtt, created, sha, onnx, clock, frame, t0


def test_pa3_swap_deferred_while_tracks_remain_then_applied_when_empty(monkeypatch, tmp_path, _motion_settings):
    pipe, agent, mqtt, created, sha, onnx, clock, frame, t0 = _pa3_setup(monkeypatch, tmp_path, 120)
    old = pipe.human_detector
    old.detect_and_track = MagicMock(return_value=[(1, PERSON)])
    pipe.process_frame(frame, current_time=t0)                              # khung YOLO: còn 1 người
    agent._handle_system_config({"ai_profile_version": 60, "model": _uploaded_spec(sha)})
    assert len(created) == 1
    # Pipeline tạo trong lúc đang chờ: nhận model mới ngay (nghiệp vụ #7)
    assert model_switcher.active_detector_kwargs()["model_path"] == str(onnx)

    pipe.process_frame(frame, current_time=t0 + 0.3)                        # còn người -> hoãn
    assert pipe.human_detector is old and pipe._pending_detector is created[0]
    assert ai_profile.get_model_info()["sha256"] != sha                     # heartbeat vẫn báo sha cũ
    assert mqtt.publish_json.call_args[0][1]["model"]["sha256"] != sha

    # Người đi, còn vật thể LOG_ONLY / ALERT: vẫn hoãn
    old.detect_and_track = MagicMock(return_value=[])
    old.last_objects = [DetectedObject("dog", "LOG_ONLY", 4, DOG)]
    pipe.process_frame(frame, current_time=t0 + 0.6)
    pipe.process_frame(frame, current_time=t0 + 0.9)
    assert pipe.human_detector is old

    # Khung YOLO không còn track nào -> khung kế thay
    old.last_objects = []
    pipe.process_frame(frame, current_time=t0 + 1.2)                        # đo được 0 track
    assert pipe.human_detector is old
    pipe.process_frame(frame, current_time=t0 + 1.5)
    assert pipe.human_detector is created[0] and created[0].reset_calls == 1 and created[0].track_calls == 1
    assert mqtt.publish_json.call_args[0][1]["model"]["sha256"] == sha     # heartbeat ngay khi thay thật


def test_pa3_forced_swap_after_max_wait_logs_warning(monkeypatch, tmp_path, _motion_settings, caplog):
    pipe, agent, mqtt, created, sha, onnx, clock, frame, t0 = _pa3_setup(monkeypatch, tmp_path, 5)
    old = pipe.human_detector
    old.detect_and_track = MagicMock(return_value=[(1, PERSON), (2, BoundingBox(400, 150, 460, 400, confidence=0.8))])
    pipe.process_frame(frame, current_time=t0)
    agent._handle_system_config({"ai_profile_version": 61, "model": _uploaded_spec(sha)})
    clock[0] += 4.9
    pipe.process_frame(frame, current_time=t0 + 4.9)
    assert pipe.human_detector is old
    clock[0] += 0.2                                                         # 5.1 s từ lúc nhận yêu cầu
    with caplog.at_level("WARNING"):
        pipe.process_frame(frame, current_time=t0 + 5.1)
    assert pipe.human_detector is created[0]
    warn = [r.getMessage() for r in caplog.records if r.levelname == "WARNING" and "Ép thay model" in r.getMessage()]
    assert len(warn) == 1 and "CAM-G4-CLS" in warn[0] and "còn 2 track" in warn[0]
    assert ai_profile.get_model_info()["sha256"] == sha


def test_pa3_zero_wait_swaps_immediately_even_with_people(monkeypatch, tmp_path, _motion_settings):
    pipe, agent, mqtt, created, sha, onnx, clock, frame, t0 = _pa3_setup(monkeypatch, tmp_path, 0)
    pipe.human_detector.detect_and_track = MagicMock(return_value=[(1, PERSON)])
    pipe.process_frame(frame, current_time=t0)
    agent._handle_system_config({"ai_profile_version": 62, "model": _uploaded_spec(sha)})
    pipe.process_frame(frame, current_time=t0 + 0.3)
    assert pipe.human_detector is created[0]


def _two_cameras(monkeypatch, tmp_path):
    """Camera A (default pipeline) và camera B (worker) trên cùng edge, cả hai đang có người."""
    pipe_a, agent, mqtt, created, sha, onnx, clock, frame, t0 = _pa3_setup(monkeypatch, tmp_path, 120)
    pipe_b = _policy_pipeline()
    pipe_b.camera_code = "CAM-G4-B"
    pipe_b._swap_now = lambda: clock[0]
    agent.active_workers["CAM-G4-B"] = SimpleNamespace(pipeline=pipe_b, is_running=True)
    for p in (pipe_a, pipe_b):
        p.human_detector.detect_and_track = MagicMock(return_value=[(1, PERSON)])
        p.process_frame(frame, current_time=t0)
    old_a, old_b = pipe_a.human_detector, pipe_b.human_detector
    agent._handle_system_config({"ai_profile_version": 80, "model": _uploaded_spec(sha)})
    assert len(created) == 2 and pipe_a._pending_detector is not None and pipe_b._pending_detector is not None
    return pipe_a, pipe_b, old_a, old_b, agent, mqtt, created, sha, onnx, frame, t0


def test_pa3_stopped_camera_does_not_hold_heartbeat_on_old_sha(monkeypatch, tmp_path, _motion_settings):
    pipe_a, pipe_b, old_a, old_b, agent, mqtt, created, sha, onnx, frame, t0 = _two_cameras(monkeypatch, tmp_path)
    pipe_b.stop()                                                           # B dừng trong lúc chờ
    assert pipe_b.io_executor is None
    pipe_a.process_frame(frame, current_time=t0 + 0.3)                      # A còn người -> vẫn chờ
    assert pipe_a.human_detector is old_a
    assert mqtt.publish_json.call_args[0][1]["model"]["sha256"] != sha
    old_a.detect_and_track = MagicMock(return_value=[])
    pipe_a.process_frame(frame, current_time=t0 + 0.6)                      # đo được 0 track
    pipe_a.process_frame(frame, current_time=t0 + 0.9)                      # A thay
    assert pipe_a.human_detector is not old_a
    assert mqtt.publish_json.call_args[0][1]["model"]["sha256"] == sha     # không còn chờ B

    # Camera B chạy lại: worker dựng pipeline mới -> nhận model mới ngay khi tạo (nghiệp vụ #7)
    import src.pipeline.video_pipeline as vp
    from src.pipeline.video_pipeline import VideoPipeline
    built = []
    monkeypatch.setattr(vp, "HumanDetector", lambda *a, **kw: built.append((a, kw)) or MagicMock())
    with patch("src.core.shared_face_cache.SharedFaceCache._refresh_cache_via_api", return_value=False):
        restarted = VideoPipeline(camera_code="CAM-G4-B")
    assert built[0][1]["model_path"] == str(onnx) and built[0][1]["imgsz"] == 640
    restarted.stop()


def test_pa3_camera_stopped_after_others_swapped_releases_heartbeat(monkeypatch, tmp_path, _motion_settings):
    pipe_a, pipe_b, old_a, old_b, agent, mqtt, created, sha, onnx, frame, t0 = _two_cameras(monkeypatch, tmp_path)
    old_a.detect_and_track = MagicMock(return_value=[])
    pipe_a.process_frame(frame, current_time=t0 + 0.3)
    pipe_a.process_frame(frame, current_time=t0 + 0.6)                      # A thay, B còn người
    assert pipe_a.human_detector is not old_a and pipe_b.human_detector is old_b
    assert mqtt.publish_json.call_args[0][1]["model"]["sha256"] != sha
    pipe_b.stop()                                                           # B dừng sau đó: không còn sự kiện thay
    agent.publish_status("ONLINE")                                          # heartbeat định kỳ kế tiếp
    assert mqtt.publish_json.call_args[0][1]["model"]["sha256"] == sha
    # B được chạy lại trên cùng pipeline: detector mới vẫn chờ, thay ở khung trống người
    old_b.detect_and_track = MagicMock(return_value=[])
    pipe_b.process_frame(frame, current_time=t0 + 0.9)
    pipe_b.process_frame(frame, current_time=t0 + 1.2)
    assert pipe_b.human_detector is created[1] and created[1].model_path == str(onnx)


def test_pa3_default_pipeline_swaps_immediately_and_never_holds_heartbeat(monkeypatch, tmp_path):
    """Pipeline mặc định thay trong commit; heartbeat vẫn chờ pipeline luồng đang có track."""
    monkeypatch.setattr(settings, "AI_MODEL_SWAP_MAX_WAIT_SECONDS", 120)
    onnx = tmp_path / "default.onnx"
    onnx.write_bytes(b"onnx-default")
    sha = _sha(onnx.read_bytes())
    monkeypatch.setattr(ma, "ensure_cached_onnx", lambda model_id, s: str(onnx))
    monkeypatch.setattr(model_switcher, "_default_detector_factory",
                        lambda path, pipe, policies, imgsz=None: _FakeDetector(path, policies=policies, imgsz=imgsz))
    default_pipe = _bare_pipeline(_FakeDetector("yolo26n.pt"))
    default_pipe._last_yolo_track_count = 3            # số đếm cũ (nếu có) không được giữ việc thay
    cam = _bare_pipeline(_FakeDetector("yolo26n.pt"))
    cam.camera_code = "CAM-G4-W"
    cam._last_yolo_track_count = 2                       # camera luồng còn người -> chờ
    agent, mqtt = _agent({"CAM-G4-W": SimpleNamespace(pipeline=cam, is_running=True)}, default_pipe)
    agent._handle_system_config({"ai_profile_version": 90, "model": _uploaded_spec(sha)})
    assert mqtt.publish_json.call_args[0][1]["model"]["sha256"] != sha   # chỉ chờ camera luồng
    assert default_pipe.human_detector.model_path == str(onnx)
    assert default_pipe._pending_detector is None
    cam._last_yolo_track_count = 0
    cam._apply_pending_detector_swap()
    assert cam.human_detector.model_path == str(onnx)
    assert mqtt.publish_json.call_args[0][1]["model"]["sha256"] == sha


def test_default_only_detector_is_replaced_before_heartbeat(monkeypatch, tmp_path):
    onnx = tmp_path / "default-only.onnx"
    onnx.write_bytes(b"onnx-default-only")
    sha = _sha(onnx.read_bytes())
    monkeypatch.setattr(ma, "ensure_cached_onnx", lambda model_id, s: str(onnx))
    new_detector = _FakeDetector(str(onnx))
    monkeypatch.setattr(model_switcher, "_default_detector_factory", lambda *_args, **_kwargs: new_detector)
    pipe = _bare_pipeline(_FakeDetector("yolo26n.pt"))
    agent, mqtt = _agent(default_pipe=pipe)
    reports = []
    mqtt.publish_json.side_effect = lambda _topic, status, **_kwargs: reports.append(
        (status["model"]["sha256"], pipe.human_detector)
    )

    agent._handle_system_config({"ai_profile_version": 90, "model": _uploaded_spec(sha)})

    assert pipe.human_detector is new_detector
    assert pipe._pending_detector is None
    assert new_detector.reset_calls == 1
    new_sha_reports = [det for reported_sha, det in reports if reported_sha == sha]
    assert new_sha_reports
    assert all(det is new_detector for det in new_sha_reports)


def test_pa3_pipeline_created_after_commit_does_not_report_sha_while_others_wait(monkeypatch, tmp_path,
                                                                                _motion_settings):
    """A đang chờ khung trống; B khởi tạo sau commit (nhận model mới) nhưng không tự ghi SHA vào heartbeat."""
    pipe_a, agent, mqtt, created, sha, onnx, clock, frame, t0 = _pa3_setup(monkeypatch, tmp_path, 120)
    pipe_a.human_detector.detect_and_track = MagicMock(return_value=[(1, PERSON)])
    pipe_a.process_frame(frame, current_time=t0)
    agent._handle_system_config({"ai_profile_version": 95, "model": _uploaded_spec(sha)})
    assert pipe_a._pending_detector is not None

    import src.pipeline.video_pipeline as vp
    from src.pipeline.video_pipeline import VideoPipeline
    built = []

    def _human_detector(*a, register_info=True, **kw):
        # Như HumanDetector thật (human_detector.py): register_info=True -> ghi SHA của file vừa nạp vào heartbeat
        built.append(dict(kw, register_info=register_info))
        if register_info:
            ai_profile.register_model(kw["model_path"])
        return MagicMock()

    monkeypatch.setattr(vp, "HumanDetector", _human_detector)
    with patch("src.core.shared_face_cache.SharedFaceCache._refresh_cache_via_api", return_value=False):
        pipe_b = VideoPipeline(camera_code="CAM-G4-B")
    assert built[0]["model_path"] == str(onnx) and built[0]["register_info"] is False
    agent.publish_status("ONLINE")
    assert mqtt.publish_json.call_args[0][1]["model"]["sha256"] != sha     # A còn chờ -> vẫn SHA cũ
    pipe_a.human_detector.detect_and_track = MagicMock(return_value=[])
    pipe_a.process_frame(frame, current_time=t0 + 0.3)
    pipe_a.process_frame(frame, current_time=t0 + 0.6)
    assert mqtt.publish_json.call_args[0][1]["model"]["sha256"] == sha     # A thay xong -> SHA mới
    pipe_b.stop()


def test_pa3_new_model_reusing_track_id_does_not_read_old_person_records(monkeypatch, tmp_path, _motion_settings):
    """
    ByteTrack mới (ultralytics BYTETracker.__init__ gọi reset_id) cấp lại ID từ 1. Hai detector giả trả cùng ID 1 cho
    2 người khác nhau: người mới không được nhận bản ghi của người cũ (_tracks, active_tracks, tailgating).
    """
    pipe, agent, mqtt, created, sha, onnx, clock, frame, t0 = _pa3_setup(monkeypatch, tmp_path, 0)
    person_b = BoundingBox(470, 160, 540, 410, confidence=0.9)     # người khác, ở xa người A
    import dataclasses
    # Đổi cài đặt qua cửa duy nhất apply_detection_settings (cổng cảnh báo được dựng lại từ đó)
    pipe.apply_detection_settings(dataclasses.replace(pipe.detection_settings, tailgating_alert_enabled=True))
    pipe.human_detector.detect_and_track = MagicMock(return_value=[(1, PERSON)])
    pipe.process_frame(frame, current_time=t0)
    old_person = pipe.analysis_engine.active_tracks[1]
    old_ctx = pipe._track_ctx(1, t0)
    old_tail = pipe.tailgating_detector._tracks.get(1)
    assert old_tail is not None and old_tail.bbox == PERSON
    agent._handle_system_config({"ai_profile_version": 96, "model": _uploaded_spec(sha)})
    created[0].detect_and_track = MagicMock(return_value=[(1, person_b)])  # detector mới: cùng ID 1, người B
    for k in range(3):
        pipe.process_frame(frame, current_time=t0 + 0.3 * (k + 1))
    assert pipe.human_detector is created[0]
    new_records = [p for p in pipe.analysis_engine.active_tracks.values() if p.bbox == person_b]
    assert len(new_records) == 1 and new_records[0] is not old_person   # B không kế thừa bản ghi của A
    new_tid = new_records[0].track_id
    assert new_tid != 1 and old_person.bbox == PERSON
    assert pipe._tracks.get(new_tid) is not old_ctx and pipe._tracks.get(1) in (None, old_ctx)
    tail = pipe.tailgating_detector._tracks
    assert tail[1] is old_tail and old_tail.bbox == PERSON          # trạng thái tailgating của A không bị B ghi đè
    assert tail[new_tid] is not old_tail and tail[new_tid].bbox == person_b
    assert tail[new_tid].first_time > old_tail.first_time            # B là track mới sinh (xét xuất hiện đột ngột)
    # Lần thay sau: ID vẫn không trùng ID đã cấp
    agent._handle_system_config({"ai_profile_version": 97, "model": _uploaded_spec(sha, {"dog": "LOG_ONLY"})})
    agent._handle_system_config({"ai_profile_version": 98, "model": {**_uploaded_spec(sha), "imgsz": 320}})
    created[-1].detect_and_track = MagicMock(return_value=[(1, PERSON)])
    pipe.process_frame(frame, current_time=t0 + 1.2)
    pipe.process_frame(frame, current_time=t0 + 1.5)
    assert pipe.human_detector is created[-1]
    newest = [p for p in pipe.analysis_engine.active_tracks.values() if p.yolo_last_seen_time == t0 + 1.5]
    assert newest and all(p.track_id > new_tid for p in newest)


def _slow_hash(monkeypatch, slow_path):
    """ai_profile._sha256_of chặn ở slow_path tới khi release được set (mô phỏng băm file lớn)."""
    import threading
    started, release = threading.Event(), threading.Event()
    real = ai_profile._sha256_of

    def _sha256_of(path):
        if str(path) == str(slow_path):
            started.set()
            assert release.wait(5)
        return real(path)

    monkeypatch.setattr(ai_profile, "_sha256_of", _sha256_of)
    return started, release


def test_h2_slow_older_generation_hash_does_not_override_newer_sha(monkeypatch, tmp_path):
    import threading
    path_a, path_b = tmp_path / "a.onnx", tmp_path / "b.onnx"
    path_a.write_bytes(b"model-a")
    path_b.write_bytes(b"model-b")
    sha_b = _sha(path_b.read_bytes())
    started, release = _slow_hash(monkeypatch, path_a)
    t = threading.Thread(target=ai_profile.register_model, args=(str(path_a),), kwargs={"generation": 1})
    t.start()
    assert started.wait(5)                                   # lượt A đang băm
    ai_profile.register_model(str(path_b), generation=2, sha256=sha_b.upper())   # lượt B ghi xong trước
    release.set()
    t.join(5)
    assert ai_profile.get_model_info()["sha256"] == sha_b    # A xong muộn không ghi đè


def test_h2_generation_zero_constructor_finishing_late_does_not_override_switch(monkeypatch, tmp_path):
    """Detector dựng lúc khởi động (thế hệ 0) băm model dựng sẵn chậm; trong lúc đó đổi model xong -> giữ SHA mới."""
    import threading
    import src.pipeline.video_pipeline as vp
    from src.pipeline.video_pipeline import VideoPipeline
    built_in = tmp_path / "yolo26n.pt"
    built_in.write_bytes(b"built-in-pt")
    # VideoPipeline lúc khởi động truyền thế hệ 0 cho HumanDetector
    seen = []
    monkeypatch.setattr(vp, "HumanDetector", lambda *a, **kw: seen.append(kw) or MagicMock())
    with patch("src.core.shared_face_cache.SharedFaceCache._refresh_cache_via_api", return_value=False):
        boot = VideoPipeline(camera_code="CAM-BOOT")
    boot.stop()
    assert seen[0]["model_generation"] == 0 and "register_info" not in seen[0]

    det = HumanDetector.__new__(HumanDetector)                # constructor thật tới bước _register_model_info
    det.model_path, det.model, det._model_generation = str(built_in), MagicMock(), 0
    started, release = _slow_hash(monkeypatch, built_in)
    t = threading.Thread(target=det._register_model_info)
    t.start()
    assert started.wait(5)

    onnx = tmp_path / "new.onnx"
    onnx.write_bytes(b"onnx-new")
    sha = _sha(onnx.read_bytes())
    monkeypatch.setattr(ma, "ensure_cached_onnx", lambda model_id, s: str(onnx))
    monkeypatch.setattr(model_switcher, "_default_detector_factory",
                        lambda path, pipe, policies, imgsz=None: _FakeDetector(path, policies=policies, imgsz=imgsz))
    agent, mqtt = _agent({}, _bare_pipeline(_FakeDetector("yolo26n.pt")))
    agent._handle_system_config({"ai_profile_version": 99, "model": _uploaded_spec(sha)})
    assert ai_profile.get_model_info()["sha256"] == sha       # SHA của khối model Backend, không cần băm file
    release.set()
    t.join(5)
    assert ai_profile.get_model_info()["sha256"] == sha       # constructor thế hệ 0 xong muộn: bỏ qua


def test_h2_switcher_reports_backend_sha_without_hashing(monkeypatch, tmp_path):
    onnx = tmp_path / "nohash.onnx"
    onnx.write_bytes(b"onnx-nohash")
    sha = _sha(onnx.read_bytes())
    monkeypatch.setattr(ma, "ensure_cached_onnx", lambda model_id, s: str(onnx))
    monkeypatch.setattr(model_switcher, "_default_detector_factory",
                        lambda path, pipe, policies, imgsz=None: _FakeDetector(path, policies=policies, imgsz=imgsz))
    monkeypatch.setattr(ai_profile, "_sha256_of", lambda path: (_ for _ in ()).throw(AssertionError("băm lại")))
    agent, mqtt = _agent({}, _bare_pipeline(_FakeDetector("yolo26n.pt")))
    agent._handle_system_config({"ai_profile_version": 100, "model": _uploaded_spec(sha)})
    assert ai_profile.get_model_info()["sha256"] == sha and ai_profile.get_apply_error() is None


def test_h3_disconnected_worker_does_not_hold_heartbeat_and_swaps_on_first_frame(monkeypatch, tmp_path,
                                                                                   _motion_settings):
    import time as _time
    pipe_a, pipe_b, old_a, old_b, agent, mqtt, created, sha, onnx, frame, t0 = _two_cameras(monkeypatch, tmp_path)
    worker_b = agent.active_workers["CAM-G4-B"]
    worker_b.is_stream_connected, worker_b.last_frame_ts = False, _time.time() - 60   # B mất RTSP
    agent.publish_status("ONLINE")
    status = mqtt.publish_json.call_args[0][1]
    assert {c["camera_code"]: c["connected"] for c in status["cameras"]}["CAM-G4-B"] is False
    assert status["model"]["sha256"] != sha                                 # A còn người -> vẫn chờ A
    pipe_a.process_frame(frame, current_time=t0 + 0.3)
    assert pipe_a.human_detector is old_a
    old_a.detect_and_track = MagicMock(return_value=[])
    pipe_a.process_frame(frame, current_time=t0 + 0.6)
    pipe_a.process_frame(frame, current_time=t0 + 0.9)                      # A thay
    assert pipe_a.human_detector is not old_a
    assert mqtt.publish_json.call_args[0][1]["model"]["sha256"] == sha     # B mất kết nối không giữ SHA cũ
    assert pipe_b.human_detector is old_b
    # B có frame lại, vẫn còn người trong khung: thay ở frame đầu tiên
    worker_b.is_stream_connected, worker_b.last_frame_ts = True, _time.time()
    pipe_b.process_frame(frame, current_time=t0 + 1.2)
    assert pipe_b.human_detector is created[1] and created[1].model_path == str(onnx)
    assert created[1].track_calls == 1


def test_pa3_max_wait_key_goes_through_system_config_and_http(monkeypatch):
    import asyncio
    import src.main as main
    from fastapi import HTTPException
    monkeypatch.setattr(settings, "AI_MODEL_SWAP_MAX_WAIT_SECONDS", 120)
    monkeypatch.setattr(settings, "FACE_MATCH_THRESHOLD", settings.FACE_MATCH_THRESHOLD)
    agent, _ = _agent({}, _bare_pipeline(_FakeDetector("yolo26n.pt")))
    agent._handle_system_config({"ai_profile_version": 70, "model_swap_max_wait_seconds": 0})
    assert settings.AI_MODEL_SWAP_MAX_WAIT_SECONDS == 0.0 and ai_profile.get_apply_error() is None
    agent._handle_system_config({"ai_profile_version": 71, "model_swap_max_wait_seconds": -1})
    assert ai_profile.get_apply_error().startswith("model_swap_max_wait_seconds:")
    # Chỉ nhận số nguyên trong [0, 1800]; sai thì từ chối cả bộ (khoá khác trong bộ cũng không áp)
    old_thr = settings.FACE_MATCH_THRESHOLD
    for bad in (1801, 2.5, "abc", True):
        agent._handle_system_config({"ai_profile_version": 73, "face_match_threshold": 0.61,
                                     "model_swap_max_wait_seconds": bad})
        assert ai_profile.get_apply_error().startswith("model_swap_max_wait_seconds:"), bad
        assert settings.AI_MODEL_SWAP_MAX_WAIT_SECONDS == 0 and settings.FACE_MATCH_THRESHOLD == old_thr
        assert ai_profile.get_running_profile_version() == 70
    agent._handle_system_config({"ai_profile_version": 74, "model_swap_max_wait_seconds": "1800"})
    assert ai_profile.get_apply_error() is None and settings.AI_MODEL_SWAP_MAX_WAIT_SECONDS == 1800
    assert isinstance(settings.AI_MODEL_SWAP_MAX_WAIT_SECONDS, int)
    monkeypatch.setattr(main, "default_pipeline", _bare_pipeline(_FakeDetector("yolo26n.pt")))
    monkeypatch.setattr(main, "edge_agent", None)
    asyncio.run(main.update_ai_runtime_config(main.AIRuntimeConfigRequest(
        ai_profile_version=72, model_swap_max_wait_seconds=45)))
    assert settings.AI_MODEL_SWAP_MAX_WAIT_SECONDS == 45.0


# ----------------------------------------------------------------------
# 5b. Pipeline tạo trong lúc đổi model, đường HTTP
# ----------------------------------------------------------------------
def test_pipeline_created_during_switch_gets_new_model(monkeypatch, tmp_path, _motion_settings):
    from test_phase3_public_corridor_ai import _make_mocked_pipeline
    onnx = tmp_path / "v3.onnx"
    onnx.write_bytes(b"onnx-v3")
    sha = _sha(onnx.read_bytes())
    created = []

    def _factory(path, pipe, policies, imgsz=None):
        det = _FakeDetector(path, policies=policies, imgsz=imgsz)
        created.append((pipe, det))
        return det

    early = _bare_pipeline(_FakeDetector("yolo26n.pt"))
    spec, err = model_switcher.parse_model_spec(_uploaded_spec(sha, {"dog": "ALERT"}))
    assert err is None
    commit = model_switcher.prepare(spec, [early], detector_factory=_factory, resolve_path=lambda s: str(onnx))
    # Camera mới bật giữa prepare và commit: lúc tạo, model có hiệu lực vẫn là model cũ
    late = _make_mocked_pipeline("CAM-LATE", is_public=False)
    assert late._pending_detector is None
    commit()
    late_det = [d for p, d in created if p is late]
    assert len(late_det) == 1 and late._pending_detector is late_det[0]
    assert late_det[0].model_path == str(onnx) and late_det[0].class_policies == {"dog": "ALERT"}
    assert early._pending_detector is not None and early._pending_detector.model_path == str(onnx)
    # Camera bật sau commit: lấy thẳng model đang có hiệu lực
    after = type("_LaterPipeline", (), {})()
    assert model_switcher.active_detector_kwargs(after) == {"model_path": str(onnx), "class_policies": {"dog": "ALERT"},
                                                            "imgsz": 640}
    assert after._model_generation == late._model_generation == 1
    assert len(created) == 2                                   # pipeline sau commit không bị nạp bù thêm


def test_late_pipeline_load_failure_sets_apply_error_but_keeps_new_version(monkeypatch, tmp_path):
    """Chốt 11/12: camera tạo trong lúc đổi model mà không nạp được model mới -> apply_error để Backend hiện Lỗi áp dụng."""
    onnx = tmp_path / "v4.onnx"
    onnx.write_bytes(b"onnx-v4")
    sha = _sha(onnx.read_bytes())
    monkeypatch.setattr(ma, "ensure_cached_onnx", lambda model_id, s: str(onnx))

    def _factory(path, pipe, policies, imgsz=None):
        if pipe.camera_code == "CAM-LATE":
            raise RuntimeError("out of memory")
        return _FakeDetector(path, policies=policies, imgsz=imgsz)

    monkeypatch.setattr(model_switcher, "_default_detector_factory", _factory)
    ai_profile.set_profile_state(30, None)
    pipe = _bare_pipeline(_FakeDetector("yolo26n.pt"))
    agent, mqtt = _agent({}, pipe)
    late = _bare_pipeline(_FakeDetector("yolo26n.pt"))
    late.camera_code = "CAM-LATE"
    original_prepare = agent._prepare_model_switch

    def _prepare_then_camera_starts(spec):
        commit = original_prepare(spec)
        model_switcher.active_detector_kwargs(late)     # camera bật giữa prepare và commit
        return commit

    monkeypatch.setattr(agent, "_prepare_model_switch", _prepare_then_camera_starts)
    agent._handle_system_config({"ai_profile_version": 31, "model": _uploaded_spec(sha)})

    expected = "model: camera CAM-LATE không nạp được model mới (RuntimeError: out of memory)"
    assert ai_profile.get_running_profile_version() == 31     # các camera khác đã chạy model mới
    assert ai_profile.get_apply_error() == expected
    assert mqtt.publish_json.call_args[0][1]["apply_error"] == expected
    assert pipe._pending_detector is None and pipe.human_detector.model_path == str(onnx)
    assert late._pending_detector is None                    # camera lỗi vẫn chạy model cũ
    # Áp lại cùng model khi camera lỗi vẫn nạp lỗi: không trả về sớm, lỗi giữ nguyên
    agent._handle_system_config({"ai_profile_version": 32, "model": _uploaded_spec(sha)})
    assert ai_profile.get_running_profile_version() == 32
    assert ai_profile.get_apply_error() == expected and late._pending_detector is None


def test_reapply_same_model_retries_failed_camera_and_clears_error_only_when_it_loads(monkeypatch, tmp_path):
    """Dùng lại fixture camera CAM-LATE nạp lỗi: lần áp sau (cùng model) phải nạp lại cho chính camera đó."""
    onnx = tmp_path / "v5.onnx"
    onnx.write_bytes(b"onnx-v5")
    sha = _sha(onnx.read_bytes())
    monkeypatch.setattr(ma, "ensure_cached_onnx", lambda model_id, s: str(onnx))
    broken = {"CAM-LATE"}

    def _factory(path, pipe, policies, imgsz=None):
        if pipe.camera_code in broken:
            raise RuntimeError("out of memory")
        return _FakeDetector(path, policies=policies, imgsz=imgsz)

    monkeypatch.setattr(model_switcher, "_default_detector_factory", _factory)
    pipe = _bare_pipeline(_FakeDetector("yolo26n.pt"))
    agent, mqtt = _agent({}, pipe)
    late = _bare_pipeline(_FakeDetector("yolo26n.pt"))
    late.camera_code = "CAM-LATE"
    original_prepare = agent._prepare_model_switch

    def _prepare_then_camera_starts(spec):
        commit = original_prepare(spec)
        model_switcher.active_detector_kwargs(late)
        return commit

    monkeypatch.setattr(agent, "_prepare_model_switch", _prepare_then_camera_starts)
    agent._handle_system_config({"ai_profile_version": 41, "model": _uploaded_spec(sha)})
    assert ai_profile.get_apply_error().startswith("model: camera CAM-LATE") and late._pending_detector is None
    monkeypatch.setattr(agent, "_prepare_model_switch", original_prepare)

    broken.clear()                                            # camera hết lỗi
    late._last_yolo_track_count = 2                           # camera còn người -> chờ khung trống
    published = mqtt.publish_json.call_count
    agent._handle_system_config({"ai_profile_version": 42, "model": _uploaded_spec(sha)})
    assert late._pending_detector is not None and late._pending_detector.model_path == str(onnx)
    assert late._model_generation == pipe._model_generation
    # H1: nạp được nhưng chưa thay thật -> lỗi giữ nguyên, camera quay lại tập chờ
    assert ai_profile.get_running_profile_version() == 42
    assert ai_profile.get_apply_error().startswith("model: camera CAM-LATE")
    assert mqtt.publish_json.call_args[0][1]["apply_error"].startswith("model: camera CAM-LATE")
    late._apply_pending_detector_swap()
    assert late.human_detector.model_path != str(onnx)       # còn người: chưa thay
    assert ai_profile.get_apply_error().startswith("model: camera CAM-LATE")
    late._last_yolo_track_count = 0
    late._apply_pending_detector_swap()                       # thay thật -> xoá lỗi, heartbeat ngay
    assert late.human_detector.model_path == str(onnx)
    assert ai_profile.get_apply_error() is None
    status = mqtt.publish_json.call_args[0][1]
    assert mqtt.publish_json.call_count > published + 1
    assert status["apply_error"] is None and status["model"]["sha256"] == sha
    # Mọi pipeline đã chạy model hiện hành: lần áp sau không nạp lại gì
    calls = []
    monkeypatch.setattr(model_switcher, "_default_detector_factory", lambda *a, **kw: calls.append(a))
    agent._handle_system_config({"ai_profile_version": 43, "model": _uploaded_spec(sha)})
    assert calls == [] and ai_profile.get_apply_error() is None


def test_h1b_resending_same_config_before_retried_camera_swaps_keeps_error_and_old_sha(monkeypatch, tmp_path):
    """Camera retry thành công nhưng chưa thay; gửi lại cùng cấu hình -> apply_error còn, heartbeat chưa báo SHA mới."""
    onnx = tmp_path / "v6.onnx"
    onnx.write_bytes(b"onnx-v6")
    sha = _sha(onnx.read_bytes())
    monkeypatch.setattr(ma, "ensure_cached_onnx", lambda model_id, s: str(onnx))
    broken = {"CAM-LATE"}

    def _factory(path, pipe, policies, imgsz=None):
        if pipe.camera_code in broken:
            raise RuntimeError("out of memory")
        return _FakeDetector(path, policies=policies, imgsz=imgsz)

    monkeypatch.setattr(model_switcher, "_default_detector_factory", _factory)
    cam = _bare_pipeline(_FakeDetector("yolo26n.pt"))
    cam.camera_code = "CAM-A"
    cam._last_yolo_track_count = 0
    late = _bare_pipeline(_FakeDetector("yolo26n.pt"))
    late.camera_code = "CAM-LATE"
    agent, mqtt = _agent({"CAM-A": SimpleNamespace(pipeline=cam, is_running=True)})
    original_prepare = agent._prepare_model_switch

    def _prepare_then_camera_starts(spec):
        commit = original_prepare(spec)
        model_switcher.active_detector_kwargs(late)
        return commit

    old_sha = ai_profile.get_model_info()["sha256"]
    monkeypatch.setattr(agent, "_prepare_model_switch", _prepare_then_camera_starts)
    agent._handle_system_config({"ai_profile_version": 110, "model": _uploaded_spec(sha)})
    monkeypatch.setattr(agent, "_prepare_model_switch", original_prepare)
    cam._apply_pending_detector_swap()                         # CAM-A thay; CAM-LATE nạp lỗi -> vẫn SHA cũ
    assert ai_profile.get_apply_error().startswith("model: camera CAM-LATE")
    assert old_sha != sha and ai_profile.get_model_info()["sha256"] == old_sha

    broken.clear()
    late._last_yolo_track_count = 3                            # còn người -> chưa thay
    agent._handle_system_config({"ai_profile_version": 111, "model": _uploaded_spec(sha)})   # retry thành công
    assert late._pending_detector is not None
    for version in (112, 113):                                 # gửi lại cùng cấu hình trước khi camera thay
        agent._handle_system_config({"ai_profile_version": version, "model": _uploaded_spec(sha)})
        status = mqtt.publish_json.call_args[0][1]
        assert ai_profile.get_running_profile_version() == version
        assert ai_profile.get_apply_error().startswith("model: camera CAM-LATE"), version
        assert status["apply_error"].startswith("model: camera CAM-LATE")
        assert status["model"]["sha256"] == old_sha
    # Cấu hình không có khối model cũng không xoá lỗi đang treo
    agent._handle_system_config({"ai_profile_version": 114, "face_match_threshold": settings.FACE_MATCH_THRESHOLD})
    assert ai_profile.get_apply_error().startswith("model: camera CAM-LATE")
    late._last_yolo_track_count = 0
    late._apply_pending_detector_swap()                        # thay thật
    status = mqtt.publish_json.call_args[0][1]
    assert ai_profile.get_apply_error() is None and status["apply_error"] is None
    assert status["model"]["sha256"] == sha
    calls = []
    monkeypatch.setattr(model_switcher, "_default_detector_factory", lambda *a, **kw: calls.append(a))
    agent._handle_system_config({"ai_profile_version": 115, "model": _uploaded_spec(sha)})
    assert calls == [] and ai_profile.get_apply_error() is None   # mọi camera đã thay: trả về sớm


def test_heartbeat_payload_built_and_published_atomically(monkeypatch, tmp_path):
    """Hai luồng heartbeat xen kẽ: luồng 1 dựng payload (SHA cũ) rồi chậm; luồng 2 chạy sau khi SHA đổi.
    Payload gửi cuối cùng phải mang SHA mới nhất."""
    import threading
    old_path, new_path = tmp_path / "old.onnx", tmp_path / "new.onnx"
    old_path.write_bytes(b"model-old")
    new_path.write_bytes(b"model-new")
    sha_old, sha_new = _sha(old_path.read_bytes()), _sha(new_path.read_bytes())
    ai_profile.register_model(str(old_path), generation=1, sha256=sha_old)
    agent, mqtt = _agent({})
    sent = []
    mqtt.publish_json.side_effect = lambda topic, payload, **kw: sent.append(payload["model"]["sha256"])
    real_collect = agent.collect_edge_status
    built, calls = threading.Event(), []

    def _collect(status="ONLINE"):
        payload = real_collect(status=status)
        calls.append(payload["model"]["sha256"])
        if len(calls) == 1:
            built.set()
            threading.Event().wait(0.3)                 # luồng 1 bị chậm giữa lúc dựng và lúc publish
        return payload

    monkeypatch.setattr(agent, "collect_edge_status", _collect)
    t1 = threading.Thread(target=agent.publish_status)
    t1.start()
    assert built.wait(5)
    ai_profile.register_model(str(new_path), generation=2, sha256=sha_new)   # model mới đã chạy thật
    t2 = threading.Thread(target=agent.publish_status)
    t2.start()
    t1.join(5)
    t2.join(5)
    assert sent[0] == sha_old and sent[-1] == sha_new, sent


def test_http_ai_runtime_applies_model_block_like_mqtt(monkeypatch, tmp_path):
    import asyncio
    from fastapi import HTTPException
    import src.main as main

    onnx = tmp_path / "http.onnx"
    onnx.write_bytes(b"onnx-http")
    sha = _sha(onnx.read_bytes())
    monkeypatch.setattr(ma, "ensure_cached_onnx", lambda model_id, s: str(onnx))
    monkeypatch.setattr(model_switcher, "_default_detector_factory",
                        lambda path, pipe, policies, imgsz=None: _FakeDetector(path, policies=policies, imgsz=imgsz))
    pipe = _bare_pipeline(_FakeDetector("yolo26n.pt"))
    pipe._model_swap_immediate = True  # Như startup của analyze-frame.
    monkeypatch.setattr(main, "default_pipeline", pipe)
    monkeypatch.setattr(main, "edge_agent", None)
    ai_profile.set_profile_state(20, None)

    res = asyncio.run(main.update_ai_runtime_config(main.AIRuntimeConfigRequest(
        ai_profile_version=21, face_match_threshold=0.55, model=_uploaded_spec(sha, {"dog": "LOG_ONLY"}))))
    assert res["success"] is True and res["ai_profile_version"] == 21
    assert ai_profile.get_running_profile_version() == 21 and ai_profile.get_apply_error() is None
    assert pipe.human_detector.model_path == str(onnx)
    assert ai_profile.get_model_info()["sha256"] == sha

    # Khối model sai: 400, version không tăng, khoá khác không áp
    with pytest.raises(HTTPException) as exc:
        asyncio.run(main.update_ai_runtime_config(main.AIRuntimeConfigRequest(
            ai_profile_version=22, face_match_threshold=0.6, model={**_uploaded_spec(sha), "sha256": None})))
    assert exc.value.status_code == 400
    assert ai_profile.get_running_profile_version() == 21 and settings.FACE_MATCH_THRESHOLD == 0.55
    assert ai_profile.get_apply_error().startswith("model: ")

    # Model dựng sẵn qua HTTP: áp được, không lỗi
    res = asyncio.run(main.update_ai_runtime_config(main.AIRuntimeConfigRequest(
        ai_profile_version=23, model=_built_in_spec())))
    assert res["ai_profile_version"] == 23 and ai_profile.get_apply_error() is None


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
    assert ma._imgsz_int(result["imgsz"]) == 640                # reply VALIDATE_MODEL gửi số nguyên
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
    assert det.imgsz == 640                                  # E1: imgsz của khối model
    assert {det.class_names[i] for i in det.track_classes} == {
        "person", "car", "bird", "cat", "dog", "horse", "sheep", "cow",
        "elephant", "bear", "zebra", "giraffe", "teddy bear",
    }
    det.detect_and_track(np.zeros((480, 640, 3), dtype=np.uint8))
    assert mqtt.publish_json.call_args[0][1]["model"]["sha256"] == sha
