"""
G1 - khoá cấu hình mới và tương thích:
- suspicious_motion_confirm_seconds -> settings.SUSPICIOUS_MOTION_CONFIRM_SECONDS (mặc định 1.0), áp lên pipeline đang chạy.
- SUSPICIOUS_MOTION_ENABLED đã bỏ (V186), chỉ còn công tắc theo camera.
- validate_system_config: khoá lạ bị bỏ qua + log debug, không làm cả bộ bị từ chối.
"""
import logging
import unittest
from types import SimpleNamespace

from src.config import Settings, settings
from src.pipeline.runtime_config import (
    RUNTIME_FIELDS,
    apply_runtime_config,
    current_runtime_config,
    validate_system_config,
)


class TestG1ConfigKeys(unittest.TestCase):
    def setUp(self):
        self._saved = settings.SUSPICIOUS_MOTION_CONFIRM_SECONDS

    def tearDown(self):
        settings.SUSPICIOUS_MOTION_CONFIRM_SECONDS = self._saved

    def test_defaults(self):
        fields = Settings.model_fields
        self.assertNotIn("SUSPICIOUS_MOTION_ENABLED", fields)   # V186: chỉ còn công tắc theo camera
        self.assertEqual(fields["SUSPICIOUS_MOTION_CONFIRM_SECONDS"].default, 1.0)

    def test_confirm_seconds_is_runtime_field_for_pipeline(self):
        self.assertEqual(
            RUNTIME_FIELDS["suspicious_motion_confirm_seconds"],
            ("SUSPICIOUS_MOTION_CONFIRM_SECONDS", ("pipeline", "suspicious_motion_confirm_seconds")),
        )

    def test_apply_confirm_seconds_to_settings_and_running_pipeline(self):
        pipe = SimpleNamespace(analysis_engine=None, human_detector=None, face_detector=None,
                               suspicious_motion_confirm_seconds=1.0)
        values, errors = apply_runtime_config({"suspicious_motion_confirm_seconds": 2.5}, pipe, [])
        self.assertEqual(errors, [])
        self.assertEqual(values, {"suspicious_motion_confirm_seconds": 2.5})
        self.assertEqual(settings.SUSPICIOUS_MOTION_CONFIRM_SECONDS, 2.5)
        self.assertEqual(pipe.suspicious_motion_confirm_seconds, 2.5)
        self.assertEqual(current_runtime_config()["suspicious_motion_confirm_seconds"], 2.5)

    def test_confirm_seconds_bad_value_rejects_whole_payload(self):
        check = validate_system_config({"suspicious_motion_confirm_seconds": "abc", "unknown_alert_cooldown": 20})
        self.assertFalse(check.ok)
        self.assertEqual(check.errors[0][0], "suspicious_motion_confirm_seconds")


class TestUnknownKeysIgnored(unittest.TestCase):
    def test_unknown_key_is_ignored_and_logged_debug(self):
        logger = logging.getLogger("src.pipeline.runtime_config")
        with self.assertLogs(logger, level="DEBUG") as cm:
            check = validate_system_config({
                "unknown_alert_cooldown": 20,
                "some_future_key": "whatever",
                "another_new_flag": {"nested": True},
                "ai_profile_version": 7,
            })
        self.assertTrue(check.ok, check.errors)
        self.assertEqual(check.values, {"unknown_alert_cooldown": 20.0})
        self.assertEqual(check.version, 7)
        debug_lines = [r.getMessage() for r in cm.records if r.levelno == logging.DEBUG]
        self.assertTrue(any("some_future_key" in m and "another_new_flag" in m for m in debug_lines), debug_lines)

    def test_known_keys_do_not_log_unknown(self):
        logger = logging.getLogger("src.pipeline.runtime_config")
        with self.assertLogs(logger, level="DEBUG") as cm:
            logger.debug("sentinel")
            check = validate_system_config({
                "unknown_alert_cooldown": 20,
                "night_allowed_access_sources": ["ACCESS_REQUEST"],
                "after_hour_start": "22:00",
                "after_hour_end": "06:00",
                "ai_profile_version": 3,
            })
        self.assertTrue(check.ok, check.errors)
        self.assertFalse(any("chưa hỗ trợ" in r.getMessage() for r in cm.records))


class TestConfirmSecondsRange(unittest.TestCase):
    def setUp(self):
        self._saved = settings.SUSPICIOUS_MOTION_CONFIRM_SECONDS

    def tearDown(self):
        settings.SUSPICIOUS_MOTION_CONFIRM_SECONDS = self._saved

    def test_zero_is_applied(self):
        pipe = SimpleNamespace(analysis_engine=None, human_detector=None, face_detector=None,
                               suspicious_motion_confirm_seconds=1.0)
        values, errors = apply_runtime_config({"suspicious_motion_confirm_seconds": 0}, pipe, [])
        self.assertEqual(errors, [])
        self.assertEqual(settings.SUSPICIOUS_MOTION_CONFIRM_SECONDS, 0.0)
        self.assertEqual(pipe.suspicious_motion_confirm_seconds, 0.0)
        self.assertTrue(validate_system_config({"suspicious_motion_confirm_seconds": 0}).ok)
        self.assertTrue(validate_system_config({"suspicious_motion_confirm_seconds": 3}).ok)

    def test_negative_and_above_three_rejected(self):
        for bad in (-0.5, 3.5):
            check = validate_system_config({"suspicious_motion_confirm_seconds": bad, "unknown_alert_cooldown": 20})
            self.assertFalse(check.ok, bad)
            self.assertEqual(check.errors[0][0], "suspicious_motion_confirm_seconds")
        pipe = SimpleNamespace(analysis_engine=None, human_detector=None, face_detector=None,
                               suspicious_motion_confirm_seconds=1.0)
        settings.SUSPICIOUS_MOTION_CONFIRM_SECONDS = 1.0
        values, errors = apply_runtime_config({"suspicious_motion_confirm_seconds": -1}, pipe, [])
        self.assertEqual(values, {})
        self.assertEqual(len(errors), 1)
        self.assertEqual(settings.SUSPICIOUS_MOTION_CONFIRM_SECONDS, 1.0)
        self.assertEqual(pipe.suspicious_motion_confirm_seconds, 1.0)


if __name__ == "__main__":
    unittest.main()
