"""
V195/V196: độ nhạy liveness (FACE_LIVENESS_MODEL_THRESHOLD) mặc định 0.3 và cấu hình được từ Backend
(liveness_model_threshold, khoảng 0.25-0.40), có hiệu lực ngay cho FaceLivenessChecker đang chạy.
"""
import pytest

from src.config import Settings, settings
from src.core.face_liveness import FaceLivenessChecker
from src.pipeline.runtime_config import apply_runtime_config


@pytest.fixture(autouse=True)
def _restore_threshold():
    saved = settings.FACE_LIVENESS_MODEL_THRESHOLD
    yield
    settings.FACE_LIVENESS_MODEL_THRESHOLD = saved


def test_default_threshold_is_0_3():
    assert Settings.model_fields["FACE_LIVENESS_MODEL_THRESHOLD"].default == 0.3


@pytest.mark.parametrize("value", [0.25, 0.30, 0.35, 0.40])
def test_backend_value_inside_range_is_applied(value):
    values, errors = apply_runtime_config({"liveness_model_threshold": value}, None, [])
    assert errors == []
    assert values["liveness_model_threshold"] == pytest.approx(value)
    assert settings.FACE_LIVENESS_MODEL_THRESHOLD == pytest.approx(value)


@pytest.mark.parametrize("value", [0.24, 0.41, 0.5, 0, -1])
def test_backend_value_outside_range_is_rejected(value):
    settings.FACE_LIVENESS_MODEL_THRESHOLD = 0.3
    values, errors = apply_runtime_config({"liveness_model_threshold": value}, None, [])
    assert "liveness_model_threshold" not in values
    assert errors
    assert settings.FACE_LIVENESS_MODEL_THRESHOLD == pytest.approx(0.3)


def test_running_checker_follows_runtime_threshold():
    checker = FaceLivenessChecker(model_paths=[], load_models=False)
    settings.FACE_LIVENESS_MODEL_THRESHOLD = 0.3
    assert checker.model_threshold == pytest.approx(0.3)
    apply_runtime_config({"liveness_model_threshold": 0.4}, None, [])
    assert checker.model_threshold == pytest.approx(0.4)
    checker.model_threshold = 0.5  # ghi đè theo từng đối tượng (test / công cụ đo) vẫn được
    assert checker.model_threshold == pytest.approx(0.5)
