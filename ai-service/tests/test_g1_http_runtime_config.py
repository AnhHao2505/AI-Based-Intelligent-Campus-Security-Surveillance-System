"""
G1: đường HTTP /api/v1/system-config/ai-runtime áp giống hệt đường MQTT: cùng apply_system_config_atomic (kiểm nguyên khối),
nhận suspicious_motion_confirm_seconds, unknown_marker_seconds, ai_profile_version; cập nhật running version / apply_error.
"""
import asyncio

import pytest
from fastapi import HTTPException

import src.main as main
from src.config import settings
from src.core import ai_profile
from src.main import AIRuntimeConfigRequest, update_ai_runtime_config
from src.pipeline.runtime_config import RUNTIME_FIELDS
from tests.test_g4_ai_profile_edge import _agent, _pipeline


@pytest.fixture(autouse=True)
def _isolated_state(monkeypatch):
    saved = {attr: getattr(settings, attr) for attr, _ in RUNTIME_FIELDS.values()}
    ai_profile.reset_for_tests()
    pipe = _pipeline()
    pipe.suspicious_motion_confirm_seconds = 1.0
    monkeypatch.setattr(main, "default_pipeline", pipe)
    monkeypatch.setattr(main, "edge_agent", None)
    yield pipe
    for attr, val in saved.items():
        setattr(settings, attr, val)
    ai_profile.reset_for_tests()


def _post(**kw):
    return asyncio.run(update_ai_runtime_config(AIRuntimeConfigRequest(**kw)))


def test_http_applies_all_new_keys_and_sets_version(_isolated_state):
    pipe = _isolated_state
    res = _post(ai_profile_version=12, suspicious_motion_confirm_seconds=0.0, unknown_marker_seconds=6,
                identity_hold_seconds=0.0)
    assert res["success"] is True and res["ai_profile_version"] == 12
    assert res["suspicious_motion_confirm_seconds"] == 0.0 and res["unknown_marker_seconds"] == 6.0
    assert pipe.suspicious_motion_confirm_seconds == 0.0
    assert settings.SUSPICIOUS_MOTION_CONFIRM_SECONDS == 0.0
    assert settings.UNKNOWN_MARKER_SECONDS == 6.0
    assert pipe.analysis_engine.identity_hold_seconds == 0.0
    assert ai_profile.get_running_profile_version() == 12
    assert ai_profile.get_apply_error() is None


def test_http_applies_animal_profile_threshold():
    res = _post(ai_profile_version=12, animal_detection_confidence=0.35)
    assert res["ai_profile_version"] == 12
    assert res["animal_detection_confidence"] == 0.35
    applied_threshold = settings.ANIMAL_DETECTION_CONFIDENCE
    assert applied_threshold == 0.35


def test_http_bad_key_applies_nothing_keeps_version_sets_apply_error(_isolated_state):
    _post(ai_profile_version=3, unknown_marker_seconds=4)
    with pytest.raises(HTTPException) as exc:
        _post(ai_profile_version=4, unknown_marker_seconds=7, suspicious_motion_confirm_seconds=3.5)
    assert exc.value.status_code == 400
    assert settings.UNKNOWN_MARKER_SECONDS == 4.0
    assert ai_profile.get_running_profile_version() == 3
    assert ai_profile.get_apply_error().startswith("suspicious_motion_confirm_seconds:")


def test_http_bad_version_is_apply_error_like_mqtt(_isolated_state):
    with pytest.raises(HTTPException):
        _post(ai_profile_version="abc", unknown_marker_seconds=5)
    http_error = ai_profile.get_apply_error()
    ai_profile.reset_for_tests()
    agent, _ = _agent({}, _pipeline())
    agent._handle_system_config({"ai_profile_version": "abc", "unknown_marker_seconds": 5})
    assert http_error == ai_profile.get_apply_error()
    assert http_error.startswith("ai_profile_version:")


def test_http_success_clears_previous_apply_error(_isolated_state):
    with pytest.raises(HTTPException):
        _post(ai_profile_version=5, identity_hold_seconds=-1)
    assert ai_profile.get_apply_error() is not None
    _post(ai_profile_version=6, identity_hold_seconds=0.5)
    assert ai_profile.get_apply_error() is None and ai_profile.get_running_profile_version() == 6


def test_http_publishes_heartbeat_when_edge_agent_running(_isolated_state, monkeypatch):
    agent, mqtt = _agent({}, _isolated_state)
    monkeypatch.setattr(main, "edge_agent", agent)
    _post(ai_profile_version=8, unknown_marker_seconds=2)
    status = mqtt.publish_json.call_args[0][1]
    assert status["ai_profile_version"] == 8 and status["apply_error"] is None
