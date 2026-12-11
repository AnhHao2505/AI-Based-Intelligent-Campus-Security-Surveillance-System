"""
Dừng StreamWorker an toàn: không release VideoCapture từ thread khác khi capture thread đang ở giữa cap.read().

Lỗi gốc (segfault 09/12): stop() gọi cap.release() TRƯỚC capture_thread.join() -> giải phóng VideoCapture trong
lúc thread kia đang ở code C của OpenCV/FFmpeg. Test dùng VideoCapture giả ghi lại thread + thứ tự gọi, không cần
model / camera thật.
"""
import threading
import time
from unittest.mock import MagicMock, patch

import pytest

from src.pipeline import stream_worker as sw


class FakeCap:
    """VideoCapture giả: read() chậm hoặc chặn trên gate, ghi lại (sự kiện, tên thread, thời điểm)."""

    def __init__(self, log, read_delay=0.0, gate=None, ok=True):
        self.log = log
        self.read_delay = read_delay
        self.gate = gate
        self.ok = ok
        self.in_read = threading.Event()
        self.release_count = 0
        self.release_threads = []

    def set(self, *a, **k):
        return True

    def read(self):
        self.log.append(("read_start", threading.current_thread().name, time.monotonic()))
        self.in_read.set()
        if self.gate is not None:
            self.gate.wait(timeout=10)
        elif self.read_delay:
            time.sleep(self.read_delay)
        self.log.append(("read_end", threading.current_thread().name, time.monotonic()))
        if self.ok:
            import numpy as np
            return True, np.zeros((4, 4, 3), dtype="uint8")
        return False, None

    def release(self):
        self.release_count += 1
        self.release_threads.append(threading.current_thread())
        self.log.append(("release", threading.current_thread().name, time.monotonic()))


@pytest.fixture
def make_worker():
    workers = []

    def _make(**_):
        with patch.object(sw, "VideoPipeline", MagicMock()), patch.object(sw, "StreamRecorder", MagicMock()):
            w = sw.CameraStreamWorker(
                camera_code="CAM-SAFE-STOP",
                rtsp_url="rtsp://127.0.0.1:554/live",
                roi_geometry={"polygons": []},
            )
        workers.append(w)
        return w

    yield _make
    for w in workers:
        w._stop_event.set()
        w.is_running = False


def _capture_factory(caps):
    """Trả về hàm thay cv2.VideoCapture: mỗi lần gọi lấy FakeCap kế tiếp."""
    created = []
    it = iter(caps)

    def factory(*a, **k):
        cap = next(it)
        created.append(cap)
        return cap

    factory.created = created
    return factory


def _wait(cond, timeout=3.0):
    end = time.monotonic() + timeout
    while time.monotonic() < end:
        if cond():
            return True
        time.sleep(0.005)
    return False


def test_stop_during_read_releases_only_after_read_returns_and_from_capture_thread(make_worker):
    log = []
    cap = FakeCap(log, read_delay=0.4)
    worker = make_worker()
    with patch.object(sw.cv2, "VideoCapture", side_effect=_capture_factory([cap])):
        worker.start()
        capture_thread = worker.capture_thread
        assert cap.in_read.wait(2.0)
        worker.stop()

    events = [e[0] for e in log]
    assert "release" in events
    assert events.index("release") > max(i for i, e in enumerate(events) if e == "read_end")
    assert cap.release_count == 1
    assert cap.release_threads == [capture_thread]
    assert cap.release_threads[0] is not threading.current_thread()
    assert not capture_thread.is_alive()


def test_join_timeout_does_not_release_from_stopping_thread(make_worker):
    log = []
    gate = threading.Event()
    cap = FakeCap(log, gate=gate)
    worker = make_worker()
    with patch.object(sw.cv2, "VideoCapture", side_effect=_capture_factory([cap])), \
            patch.object(sw, "_THREAD_JOIN_TIMEOUT", 0.2):
        worker.start()
        capture_thread = worker.capture_thread
        assert cap.in_read.wait(2.0)

        t0 = time.monotonic()
        worker.stop()
        assert time.monotonic() - t0 < 1.5

        assert worker.is_running is False
        assert cap.release_count == 0, "stop() không được release cap khi capture thread còn kẹt trong read()"
        assert capture_thread.is_alive()

        gate.set()
        capture_thread.join(timeout=3.0)

    assert not capture_thread.is_alive()
    assert cap.release_count == 1
    assert cap.release_threads == [capture_thread]


def test_stop_twice_and_concurrently_releases_once(make_worker):
    log = []
    cap = FakeCap(log, read_delay=0.2)
    worker = make_worker()
    with patch.object(sw.cv2, "VideoCapture", side_effect=_capture_factory([cap])):
        worker.start()
        assert cap.in_read.wait(2.0)

        errors = []

        def _stop():
            try:
                worker.stop()
            except Exception as ex:  # pragma: no cover
                errors.append(ex)

        threads = [threading.Thread(target=_stop) for _ in range(2)]
        for t in threads:
            t.start()
        for t in threads:
            t.join(timeout=5.0)
        worker.stop()
        worker.stop()

    assert errors == []
    assert not any(t.is_alive() for t in threads)
    assert cap.release_count == 1
    assert worker.pipeline.stop.call_count == 1


def test_stop_without_start_is_safe_and_idempotent(make_worker):
    worker = make_worker()
    worker.stop()
    worker.stop()
    assert worker.pipeline.stop.call_count == 1


def test_no_new_capture_created_when_stop_arrives_during_reconnect(make_worker):
    log = []
    cap1 = FakeCap(log, ok=False)
    cap2 = FakeCap(log, ok=False)
    factory = _capture_factory([cap1, cap2])
    worker = make_worker()
    with patch.object(sw.cv2, "VideoCapture", side_effect=factory), \
            patch.object(sw, "_READ_FAIL_BACKOFF", 0.001), \
            patch.object(sw, "_RECONNECT_DELAY", 5.0):
        worker.start()
        capture_thread = worker.capture_thread
        # chờ tới khi cap1 đã bị release (capture thread đang ngủ trong khoảng chờ reconnect)
        assert _wait(lambda: cap1.release_count == 1)

        t0 = time.monotonic()
        worker.stop()
        assert time.monotonic() - t0 < 1.5, "chờ reconnect phải bị ngắt bởi stop()"

    assert len(factory.created) == 1, "không được tạo VideoCapture mới sau khi đã dừng"
    assert cap1.release_count == 1
    assert cap1.release_threads == [capture_thread]
    assert cap2.release_count == 0
    assert not capture_thread.is_alive()


def test_restart_after_stuck_stop_does_not_revive_old_thread(make_worker):
    log = []
    gate = threading.Event()
    old_cap = FakeCap(log, gate=gate)
    new_cap = FakeCap(log, read_delay=0.01)
    worker = make_worker()
    with patch.object(sw.cv2, "VideoCapture", side_effect=_capture_factory([old_cap, new_cap])), \
            patch.object(sw, "_THREAD_JOIN_TIMEOUT", 0.2):
        worker.start()
        old_thread = worker.capture_thread
        assert old_cap.in_read.wait(2.0)
        worker.stop()
        assert old_thread.is_alive()

        worker.start()
        new_thread = worker.capture_thread
        assert new_thread is not old_thread
        assert new_cap.in_read.wait(2.0)

        gate.set()
        old_thread.join(timeout=3.0)
        assert not old_thread.is_alive(), "thread cũ phải thoát dù worker đã chạy lại"
        assert old_cap.release_count == 1
        assert old_cap.release_threads == [old_thread]
        assert new_cap.release_count == 0
        assert new_thread.is_alive()

        worker.stop()
    assert new_cap.release_count == 1
    assert new_cap.release_threads == [new_thread]
