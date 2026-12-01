"""
Job xoá video định kỳ phải xoá cả thumbnail .jpg đi kèm và dọn thumbnail mồ côi quá hạn.
"""
from datetime import datetime, timedelta, timezone
from unittest.mock import MagicMock

from src.integration.storage_service import StorageService


def _obj(name: str, age_hours: float) -> MagicMock:
    obj = MagicMock()
    obj.object_name = name
    obj.last_modified = datetime.now(timezone.utc) - timedelta(hours=age_hours)
    return obj


def _run(objects, **kwargs):
    storage = StorageService.__new__(StorageService)
    storage.is_connected = True
    storage.bucket_recordings = "camera-recordings"
    storage.client = MagicMock()
    storage.client.list_objects.return_value = objects
    kwargs.setdefault("retention_hours", 1.0)
    returned = storage.enforce_recording_retention("CAM-01", **kwargs)
    removed = [c.args[1] for c in storage.client.remove_object.call_args_list]
    return returned, removed


def test_expired_video_removes_its_thumbnail():
    returned, removed = _run([_obj("CAM-01/a.mp4", 2), _obj("CAM-01/a.jpg", 2)])
    assert sorted(removed) == ["CAM-01/a.jpg", "CAM-01/a.mp4"]
    # Chỉ key video được trả về (dùng để phát sự kiện RECORDING_DELETED)
    assert returned == ["CAM-01/a.mp4"]


def test_expired_video_without_thumbnail():
    returned, removed = _run([_obj("CAM-01/a.mp4", 2)])
    assert removed == ["CAM-01/a.mp4"]
    assert returned == ["CAM-01/a.mp4"]


def test_expired_orphan_thumbnail_is_removed():
    returned, removed = _run([_obj("CAM-01/orphan.jpg", 2)])
    assert removed == ["CAM-01/orphan.jpg"]
    assert returned == []


def test_fresh_orphan_thumbnail_is_kept():
    returned, removed = _run([_obj("CAM-01/orphan.jpg", 0.1)])
    assert removed == []
    assert returned == []


def test_fresh_video_and_thumbnail_are_kept():
    # Thumbnail cũ hơn hạn nhưng video cùng tên còn hạn thì không được coi là mồ côi
    returned, removed = _run([_obj("CAM-01/a.mp4", 0.1), _obj("CAM-01/a.jpg", 2)])
    assert removed == []
    assert returned == []


def test_max_segments_counts_videos_only_and_removes_thumbnail():
    objects = [
        _obj("CAM-01/a.mp4", 0.3), _obj("CAM-01/a.jpg", 0.3),
        _obj("CAM-01/b.mp4", 0.2), _obj("CAM-01/b.jpg", 0.2),
        _obj("CAM-01/c.mp4", 0.1), _obj("CAM-01/c.jpg", 0.1),
    ]
    returned, removed = _run(objects, max_segments=2)
    assert returned == ["CAM-01/a.mp4"]
    assert sorted(removed) == ["CAM-01/a.jpg", "CAM-01/a.mp4"]


def test_thumbnail_delete_failure_does_not_stop_video_cleanup():
    storage = StorageService.__new__(StorageService)
    storage.is_connected = True
    storage.bucket_recordings = "camera-recordings"
    storage.client = MagicMock()
    storage.client.list_objects.return_value = [
        _obj("CAM-01/a.mp4", 2), _obj("CAM-01/a.jpg", 2), _obj("CAM-01/b.mp4", 2),
    ]

    def _remove(bucket, name):
        if name.endswith(".jpg"):
            raise RuntimeError("boom")

    storage.client.remove_object.side_effect = _remove
    assert storage.enforce_recording_retention("CAM-01", retention_hours=1.0) == ["CAM-01/a.mp4", "CAM-01/b.mp4"]
