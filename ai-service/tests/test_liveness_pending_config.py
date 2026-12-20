"""
V201: thời gian CHỜ XÁC MINH khi mặt khớp nhưng quá nhỏ để kiểm tra người thật (FACE_LIVENESS_PENDING_MAX_SECONDS)
cấu hình được từ Backend (liveness_pending_max_seconds, khoảng 1-3 giây); cỡ mặt tối thiểu để chạy MiniFASNet mặc định 32 px (chỉ ở config.py / .env).
"""
import pytest

from src.config import Settings, settings
from src.core.face_liveness import REASON_FACE_TOO_SMALL, FaceLivenessChecker
from src.pipeline.runtime_config import apply_runtime_config, current_runtime_config


@pytest.fixture(autouse=True)
def _restore_settings():
    saved = settings.FACE_LIVENESS_PENDING_MAX_SECONDS
    yield
    settings.FACE_LIVENESS_PENDING_MAX_SECONDS = saved


def test_min_face_px_default_is_32():
    assert Settings.model_fields["FACE_LIVENESS_MODEL_MIN_FACE_PX"].default == 32


def test_face_between_32_and_64_px_is_checked_not_too_small():
    checker = FaceLivenessChecker(model_paths=[], load_models=False)
    checker.model_min_face_px = Settings.model_fields["FACE_LIVENESS_MODEL_MIN_FACE_PX"].default
    checker._models = [object()]  # chỉ để vượt nhánh "thiếu model"; chấm điểm được thay bên dưới
    checker.model_live_scores = lambda frame, boxes: [0.9] * len(boxes)
    results = checker.check_many(None, [((0, 0, 40, 40), None), ((0, 0, 31, 31), None)])
    assert results[0].reason != REASON_FACE_TOO_SMALL
    assert results[0].verdict == "LIVE"
    assert results[1].reason == REASON_FACE_TOO_SMALL


@pytest.mark.parametrize("value", [1, 1.0, 2.5, 3])
def test_pending_value_inside_range_is_applied(value):
    values, errors = apply_runtime_config({"liveness_pending_max_seconds": value}, None, [])
    assert errors == []
    assert values["liveness_pending_max_seconds"] == pytest.approx(value)
    assert settings.FACE_LIVENESS_PENDING_MAX_SECONDS == pytest.approx(value)
    assert current_runtime_config()["liveness_pending_max_seconds"] == pytest.approx(value)


@pytest.mark.parametrize("value", [0, 0.5, 3.1, 6, -1, "abc"])
def test_pending_value_outside_range_is_rejected(value):
    settings.FACE_LIVENESS_PENDING_MAX_SECONDS = 3.0
    values, errors = apply_runtime_config({"liveness_pending_max_seconds": value}, None, [])
    assert "liveness_pending_max_seconds" not in values
    assert errors
    assert settings.FACE_LIVENESS_PENDING_MAX_SECONDS == pytest.approx(3.0)


def test_rest_request_model_keeps_liveness_keys():
    from src.main import AIRuntimeConfigRequest

    req = AIRuntimeConfigRequest(liveness_model_threshold=0.35, liveness_pending_max_seconds=2.0)
    payload = req.model_dump(exclude_none=True)
    assert payload == {"liveness_model_threshold": 0.35, "liveness_pending_max_seconds": 2.0}
