"""
G1: khoá AI Profile mà Backend cho min = 0 (ai_profile_param_specs V170 / V175) phải áp được giá trị 0, không thành apply_error.
Khoảng Backend: identity_hold_seconds [0, 3], suspicious_motion_confirm_seconds [0, 3].
"""
import pytest

from src.config import settings
from src.core import ai_profile
from src.pipeline.runtime_config import RUNTIME_FIELDS, parse_runtime_config
from tests.test_g4_ai_profile_edge import _agent, _pipeline


@pytest.fixture(autouse=True)
def _isolated_state():
    saved = {attr: getattr(settings, attr) for attr, _ in RUNTIME_FIELDS.values()}
    ai_profile.reset_for_tests()
    yield
    for attr, val in saved.items():
        setattr(settings, attr, val)
    ai_profile.reset_for_tests()


def test_hold_zero_applies_without_apply_error():
    pipe = _pipeline()
    agent, _ = _agent({}, pipe)
    agent._handle_system_config({"ai_profile_version": 9, "identity_grace_seconds": 1.5, "identity_hold_seconds": 0})
    assert ai_profile.get_apply_error() is None
    assert ai_profile.get_running_profile_version() == 9
    assert settings.ACCESS_RESOLUTION_HOLD_SECONDS == 0.0
    assert pipe.analysis_engine.identity_hold_seconds == 0.0


def test_hold_and_confirm_zero_together_apply():
    pipe = _pipeline()
    pipe.suspicious_motion_confirm_seconds = 1.0
    agent, _ = _agent({}, pipe)
    agent._handle_system_config({"ai_profile_version": 10, "identity_hold_seconds": 0.0,
                                 "suspicious_motion_confirm_seconds": 0.0})
    assert ai_profile.get_apply_error() is None
    assert pipe.analysis_engine.identity_hold_seconds == 0.0
    assert pipe.suspicious_motion_confirm_seconds == 0.0


def test_grace_zero_applies_without_apply_error():
    pipe = _pipeline()
    agent, _ = _agent({}, pipe)
    agent._handle_system_config({"ai_profile_version": 11, "identity_grace_seconds": 0, "identity_hold_seconds": 0})
    assert ai_profile.get_apply_error() is None
    assert ai_profile.get_running_profile_version() == 11
    assert settings.ACCESS_RESOLUTION_GRACE_PERIOD_SECONDS == 0.0
    assert pipe.analysis_engine.access_grace_period == 0.0


@pytest.mark.parametrize("key", ["identity_grace_seconds", "identity_hold_seconds", "suspicious_motion_confirm_seconds"])
def test_backend_zero_min_keys_accept_zero_reject_negative(key):
    values, errors = parse_runtime_config({key: 0})
    assert errors == [] and values[key] == 0.0
    _, errors = parse_runtime_config({key: -0.1})
    assert len(errors) == 1 and key in errors[0]


@pytest.mark.parametrize("key", ["access_check_timeout_seconds",
                                 "suspicious_motion_min_duration", "unknown_marker_seconds"])
def test_backend_positive_min_keys_still_reject_zero(key):
    _, errors = parse_runtime_config({key: 0})
    assert len(errors) == 1 and key in errors[0]
