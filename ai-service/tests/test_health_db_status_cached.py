"""
/health không được mở kết nối DB theo từng lần gọi; db_connected lấy từ kết quả kiểm tra nền.
"""
from unittest.mock import MagicMock, patch

import pytest
from fastapi.testclient import TestClient

import src.main as main_mod


@pytest.fixture(autouse=True)
def reset_db_health():
    saved = dict(main_mod.db_health_state)
    main_mod.db_health_state.update(connected=False, checked_at=None)
    yield
    main_mod.db_health_state.update(saved)


def test_health_does_not_open_db_connection():
    pipeline = MagicMock()
    with patch.object(main_mod, "default_pipeline", pipeline):
        client = TestClient(main_mod.app)
        for _ in range(50):
            data = client.get("/health").json()
    pipeline.face_matcher._get_connection.assert_not_called()
    assert data["db_connected"] is False
    assert data["db_checked_at"] is None


def test_health_reports_last_probe_result():
    pipeline = MagicMock()
    with patch.object(main_mod, "default_pipeline", pipeline):
        main_mod.probe_db_health()
        data = TestClient(main_mod.app).get("/health").json()
    pipeline.face_matcher._get_connection.assert_called_once()
    pipeline.face_matcher._get_connection.return_value.close.assert_called_once()
    assert data["db_connected"] is True
    assert data["db_checked_at"] is not None


def test_probe_failure_marks_db_disconnected():
    pipeline = MagicMock()
    pipeline.face_matcher._get_connection.side_effect = RuntimeError("DB down")
    main_mod.db_health_state.update(connected=True, checked_at=1.0)
    with patch.object(main_mod, "default_pipeline", pipeline):
        main_mod.probe_db_health()
    assert main_mod.db_health_state["connected"] is False
    assert main_mod.db_health_state["checked_at"] > 1.0


def test_probe_interval_is_at_least_30_seconds():
    assert main_mod.DB_HEALTH_CHECK_INTERVAL_SECONDS >= 30.0
