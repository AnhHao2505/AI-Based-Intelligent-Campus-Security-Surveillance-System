"""
Đồng bộ đồng hồ giữa AI Service (máy cục bộ / Edge) và Backend (hệ thống deploy).

Dùng một nguồn giờ chuẩn duy nhất (Backend server time) để `detected_at` của sự cố
và đồng hồ Live trên trình duyệt (WebRtcPlayer `serverNowMs`) không bị chênh nhau
khi đồng hồ OS giữa máy AI và server lệch vài chục giây.
"""
import logging
import threading
import time
from email.utils import parsedate_to_datetime
from typing import Any, Optional

from ..config import INTERNAL_SERVICE_KEY_HEADER, settings
from .http_client import get_http_session

logger = logging.getLogger(__name__)

_MAX_ACCEPTED_RTT_SECONDS = 5.0

_offset_lock = threading.Lock()
_clock_offset_seconds: float = 0.0
_has_synced: bool = False


def get_clock_offset_seconds() -> float:
    """Trả về độ lệch (giây) hiện tại: server_epoch ≈ local_epoch + offset."""
    with _offset_lock:
        return _clock_offset_seconds


def set_clock_offset_seconds(offset_seconds: float) -> None:
    """Đặt trực tiếp clock offset (chủ yếu dùng cho unit test)."""
    global _clock_offset_seconds, _has_synced
    with _offset_lock:
        _clock_offset_seconds = float(offset_seconds)
        _has_synced = True


def reset_clock_offset() -> None:
    """Reset clock offset về 0.0 (chủ yếu dùng cho unit test)."""
    global _clock_offset_seconds, _has_synced
    with _offset_lock:
        _clock_offset_seconds = 0.0
        _has_synced = False


def synced_time() -> float:
    """Epoch seconds đã bù clock offset theo Backend."""
    return time.time() + get_clock_offset_seconds()


def to_synced_epoch(local_epoch: float) -> float:
    """Quy đổi một mốc `time.time()` cục bộ sang epoch đã bù theo Backend."""
    return float(local_epoch) + get_clock_offset_seconds()


def update_clock_offset_from_server_ms(
    server_now_ms: float,
    req_start_ts: float,
    req_end_ts: float,
) -> Optional[float]:
    """
    Cập nhật clock offset từ `serverNowMs` của Backend, có bù nửa RTT.
    Bỏ qua mẫu nếu RTT quá lớn (> 5s) để tránh nhiễu mạng làm sai lệch đồng hồ.
    """
    global _clock_offset_seconds, _has_synced
    try:
        srv_ms = float(server_now_ms)
    except (TypeError, ValueError):
        return None
    if srv_ms <= 0:
        return None

    rtt = max(0.0, float(req_end_ts) - float(req_start_ts))
    if rtt > _MAX_ACCEPTED_RTT_SECONDS:
        logger.debug("Bỏ qua mẫu sync giờ Backend do RTT quá cao (%.2fs)", rtt)
        return None

    local_mid = float(req_start_ts) + rtt / 2.0
    new_offset = (srv_ms / 1000.0) - local_mid

    with _offset_lock:
        prev_offset = _clock_offset_seconds
        first_sync = not _has_synced
        _clock_offset_seconds = new_offset
        _has_synced = True

    if (first_sync and abs(new_offset) >= 0.5) or abs(new_offset - prev_offset) >= 1.0:
        logger.info(
            "⏱️ [ClockSync] Đồng bộ giờ AI <-> Backend: offset=%+.3fs (RTT=%.0fms)",
            new_offset,
            rtt * 1000.0,
        )
    else:
        logger.debug(
            "⏱️ [ClockSync] Cập nhật offset=%+.3fs (RTT=%.0fms)",
            new_offset,
            rtt * 1000.0,
        )
    return new_offset


def update_clock_offset_from_http_response(
    resp: Any,
    req_start_ts: float,
    req_end_ts: float,
) -> Optional[float]:
    """
    Trích thời gian Backend từ JSON `data.serverNowMs` (chính xác ms)
    hoặc fallback từ HTTP header `Date` (độ chính xác 1s, hoạt động cả với Backend bản cũ).
    """
    if resp is None:
        return None

    try:
        body = resp.json()
        if isinstance(body, dict):
            data = body.get("data") if isinstance(body.get("data"), dict) else body
            server_ms = data.get("serverNowMs") if isinstance(data, dict) else None
            if server_ms is not None:
                return update_clock_offset_from_server_ms(server_ms, req_start_ts, req_end_ts)
    except Exception:
        pass

    headers = getattr(resp, "headers", None)
    if headers:
        date_hdr = headers.get("Date") or headers.get("date")
        if date_hdr:
            try:
                dt = parsedate_to_datetime(date_hdr)
                return update_clock_offset_from_server_ms(
                    dt.timestamp() * 1000.0,
                    req_start_ts,
                    req_end_ts,
                )
            except Exception:
                pass
    return None


def sync_clock_with_backend(timeout: float = 3.0) -> Optional[float]:
    """
    Gọi Backend `/api/internal/ai/time` để đồng bộ đồng hồ.
    Nếu Backend chưa có endpoint `/time` (404), fallback sang `/api/internal/ai/runtime-config`
    để lấy HTTP `Date` header.
    """
    backend_url = getattr(settings, "BACKEND_API_URL", "http://localhost:8080").rstrip("/")
    headers = {INTERNAL_SERVICE_KEY_HEADER: getattr(settings, "INTERNAL_SERVICE_KEY", "")}
    session = get_http_session()

    for path in ("/api/internal/ai/time", "/api/internal/ai/runtime-config"):
        url = f"{backend_url}{path}"
        try:
            t0 = time.time()
            resp = session.get(url, headers=headers, timeout=timeout)
            t1 = time.time()
            if resp.status_code == 200:
                offset = update_clock_offset_from_http_response(resp, t0, t1)
                if offset is not None:
                    return offset
            elif resp.status_code != 404:
                # Kể cả response khác 200 (trừ 404) vẫn có thể mang header Date từ server
                offset = update_clock_offset_from_http_response(resp, t0, t1)
                if offset is not None:
                    return offset
        except Exception as e:
            logger.debug("Không thể sync giờ từ %s: %s", url, e)
            return None
    return None
