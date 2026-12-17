"""NMS của SCRFD phải tính IoU theo bbox [x1, y1, x2, y2] đúng, không gộp nhầm hai mặt đứng sát nhau."""
import numpy as np

from src.core.face_detector import FaceDetector


def _keep(boxes, scores, nms=0.30):
    return sorted(FaceDetector._nms_keep(np.array(boxes, dtype=np.float32), np.array(scores, dtype=np.float32), 0.5, nms).tolist())


def test_two_adjacent_faces_are_both_kept():
    # IoU thật ~0.25 < 0.30: là hai mặt khác nhau (trước khi sửa, code chỉ giữ 1)
    assert _keep([[100, 100, 200, 220], [160, 100, 260, 220]], [0.9, 0.8]) == [0, 1]


def test_far_apart_faces_are_both_kept():
    assert _keep([[100, 100, 200, 220], [800, 400, 900, 520]], [0.9, 0.8]) == [0, 1]


def test_duplicate_detections_of_same_face_collapse_to_best():
    assert _keep([[100, 100, 200, 220], [104, 102, 204, 222], [98, 99, 198, 219]], [0.7, 0.95, 0.6]) == [1]


def test_overlapping_above_threshold_keeps_higher_score_only():
    # IoU thật ~0.43 > 0.30
    assert _keep([[100, 100, 200, 220], [140, 100, 240, 220]], [0.6, 0.9]) == [1]


def test_faces_far_from_origin_not_merged():
    # bbox lớn toạ độ: định dạng sai làm hộp "to ra" theo x2,y2 nên dễ gộp nhầm
    assert _keep([[1500, 800, 1560, 880], [1600, 800, 1660, 880]], [0.9, 0.8]) == [0, 1]


def test_single_face_and_empty_input():
    assert _keep([[10, 10, 60, 80]], [0.9]) == [0]
    assert FaceDetector._nms_keep(np.zeros((0, 4), dtype=np.float32), np.zeros((0,), dtype=np.float32), 0.5, 0.3).size == 0
