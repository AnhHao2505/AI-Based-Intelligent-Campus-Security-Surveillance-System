"""
G1: log DEBUG theo từng track (tắt mặc định, bật bằng AI_TRACK_DEBUG_LOG=true) để đo tốc độ chạy tối đa còn bắt được:
số frame được detect, frame đầu tiên có track_id, lúc vào / ra ROI, bước chân lớn nhất.
"""
import logging

import pytest

from src.config import Settings, settings
from src.core.entity import BoundingBox, Point
from src.core.frame_analysis_engine import FrameAnalysisEngine
from src.utils import logger as ai_logger

CAM = "CAM-G1-DBG"
ROI = [Point(200, 100), Point(400, 100), Point(400, 300), Point(200, 300)]
LEFT, INSIDE, RIGHT = BoundingBox(50, 150, 100, 250), BoundingBox(270, 150, 330, 250), BoundingBox(450, 150, 500, 250)
TRACK_LOGGER = "ai_service.track_debug"


def _run_fast_pass(engine):
    for t, box in ((0.0, LEFT), (0.1, INSIDE), (0.4, RIGHT)):
        engine.process_frame(detected_tracks=[(1, box)], roi_polygon=ROI, camera_code=CAM, current_time=t)
    engine.process_frame(detected_tracks=[], roi_polygon=ROI, camera_code=CAM, current_time=10.0)  # xoá track


def _engine():
    return FrameAnalysisEngine(max_inactive_seconds=4.0, access_grace_period=1.5, unknown_alert_cooldown=30.0,
                               camera_unknown_min_interval=3.0)


def test_disabled_by_default(caplog):
    assert Settings.model_fields["AI_TRACK_DEBUG_LOG"].default is False
    engine = _engine()
    with caplog.at_level(logging.DEBUG, logger=TRACK_LOGGER):
        _run_fast_pass(engine)
    assert [r for r in caplog.records if r.name == TRACK_LOGGER] == []
    assert engine._track_debug_stats == {}


def test_enabled_logs_first_frame_roi_enter_exit_and_summary(monkeypatch, caplog):
    monkeypatch.setattr(settings, "AI_TRACK_DEBUG_LOG", True)
    engine = _engine()
    with caplog.at_level(logging.DEBUG, logger=TRACK_LOGGER):
        _run_fast_pass(engine)
    lines = [r.getMessage() for r in caplog.records if r.name == TRACK_LOGGER]
    assert any("#1 frame đầu có track_id t=0.000 chân=(75,250)" in m for m in lines), lines
    assert any("#1 VÀO ROI t=0.100 frame thứ 2" in m for m in lines), lines
    assert any("#1 RA ROI t=0.400 frame thứ 3" in m and "trong ROI 0.300s" in m for m in lines), lines
    summary = [m for m in lines if "#1 kết thúc" in m]
    assert len(summary) == 1
    assert "3 frame detect" in summary[0] and "vào ROI t=0.1" in summary[0] and "ra ROI t=0.4" in summary[0]
    assert "bước lớn nhất 225px" in summary[0]                     # (75 -> 300) rồi (300 -> 475): lớn nhất 225px
    assert "tốc độ lớn nhất 2250px/s" in summary[0]                 # 225px trong 0.1s
    assert engine._track_debug_stats == {}


def test_crossing_is_logged(monkeypatch, caplog):
    monkeypatch.setattr(settings, "AI_TRACK_DEBUG_LOG", True)
    engine = _engine()
    with caplog.at_level(logging.DEBUG, logger=TRACK_LOGGER):
        engine.process_frame(detected_tracks=[(2, LEFT)], roi_polygon=ROI, camera_code=CAM, current_time=0.0)
        engine.process_frame(detected_tracks=[(2, RIGHT)], roi_polygon=ROI, camera_code=CAM, current_time=0.1)
    assert any("#2 CẮT NGANG ROI t=0.100" in r.getMessage() for r in caplog.records if r.name == TRACK_LOGGER)


@pytest.fixture
def _restore_logging():
    root = logging.getLogger()
    saved_level, saved_handlers = root.level, list(root.handlers)
    track = logging.getLogger(TRACK_LOGGER)
    saved_track_level = track.level
    saved_init = ai_logger._logging_initialized
    yield
    for h in list(root.handlers):
        root.removeHandler(h)
    for h in saved_handlers:
        root.addHandler(h)
    root.setLevel(saved_level)
    track.setLevel(saved_track_level)
    ai_logger._logging_initialized = saved_init


def test_env_var_enables_only_track_debug_logger(monkeypatch, _restore_logging):
    monkeypatch.setenv("AI_TRACK_DEBUG_LOG", "true")
    ai_logger.setup_ai_logging(level="INFO", use_colors=False, force_reinit=True)
    assert logging.getLogger(TRACK_LOGGER).isEnabledFor(logging.DEBUG)
    assert not logging.getLogger("src.core.frame_analysis_engine").isEnabledFor(logging.DEBUG)

    monkeypatch.setenv("AI_TRACK_DEBUG_LOG", "false")
    ai_logger.setup_ai_logging(level="INFO", use_colors=False, force_reinit=True)
    assert not logging.getLogger(TRACK_LOGGER).isEnabledFor(logging.DEBUG)
