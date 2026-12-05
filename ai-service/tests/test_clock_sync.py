import time
from types import SimpleNamespace
from unittest.mock import patch

import pytest

from src.core.entity import SecurityAlertEvent, format_utc_iso_ms
from src.utils import clock_sync


@pytest.fixture(autouse=True)
def _reset_clock():
    clock_sync.reset_clock_offset()
    yield
    clock_sync.reset_clock_offset()


def test_update_clock_offset_from_server_ms_with_rtt():
    # Local clock 1000.0 -> 1000.2 (RTT 0.2s, midpoint 1000.1); server is 1020.1s -> offset = +20.0s
    offset = clock_sync.update_clock_offset_from_server_ms(
        server_now_ms=1020_100.0,
        req_start_ts=1000.0,
        req_end_ts=1000.2,
    )
    assert offset == pytest.approx(20.0, abs=1e-6)
    assert clock_sync.get_clock_offset_seconds() == pytest.approx(20.0, abs=1e-6)


def test_update_clock_offset_ignores_high_rtt():
    clock_sync.set_clock_offset_seconds(5.0)
    offset = clock_sync.update_clock_offset_from_server_ms(
        server_now_ms=2000_000.0,
        req_start_ts=1000.0,
        req_end_ts=1006.0,
    )
    assert offset is None
    assert clock_sync.get_clock_offset_seconds() == pytest.approx(5.0, abs=1e-6)


def test_update_clock_offset_from_http_date_header_fallback():
    # Backend bản cũ chưa có serverNowMs -> fallback sang HTTP Date header
    # Sat, 05 Dec 2026 06:33:56 GMT == 1796452436.0 epoch seconds
    resp = SimpleNamespace(
        json=lambda: {"data": {"face_match_threshold": 0.5}},
        headers={"Date": "Sat, 05 Dec 2026 06:33:56 GMT"},
    )
    local_mid = 1796452416.0  # chậm 20s so với server
    offset = clock_sync.update_clock_offset_from_http_response(
        resp, req_start_ts=local_mid - 0.05, req_end_ts=local_mid + 0.05
    )
    assert offset == pytest.approx(20.0, abs=1e-3)


def test_format_utc_iso_ms_applies_offset_only_when_ts_omitted():
    clock_sync.set_clock_offset_seconds(20.0)
    with patch.object(time, "time", return_value=1700000000.0):
        evt = SecurityAlertEvent(camera_code="CAM-001")
    # 1700000000 + 20 = 1700000020 -> 2023-11-14T22:13:40.000Z
    assert evt.detected_at == "2023-11-14T22:13:40.000Z"

    # Truyền ts tường minh vẫn giữ nguyên (không cộng đúp)
    assert format_utc_iso_ms(1700000000.0) == "2023-11-14T22:13:20.000Z"
    assert format_utc_iso_ms(clock_sync.to_synced_epoch(1700000000.0)) == "2023-11-14T22:13:40.000Z"
