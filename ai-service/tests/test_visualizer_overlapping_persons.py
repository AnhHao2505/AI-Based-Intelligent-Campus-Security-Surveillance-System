from unittest.mock import patch
import numpy as np

from src.core.entity import BoundingBox, FaceDetectionResult, Point, RoiPolygonConfig, TrackedPerson
from src.core.frame_analysis_engine import FrameAnalysisEngine
from src.utils.visualizer import FrameVisualizer


def _drawn_labels_and_positions(persons, only_in_roi: bool = False, shape=(720, 1280, 3)):
    frame = np.zeros(shape, dtype=np.uint8)
    with patch("src.utils.visualizer.cv2.putText", wraps=None) as mock_put_text:
        rendered = FrameVisualizer.draw_tracked_persons(frame, persons, only_in_roi=only_in_roi)
    items = [(c.args[1], c.args[2]) for c in mock_put_text.call_args_list]
    return rendered, items


def test_8b_stranger_sneaking_behind_authorized_person_is_not_hidden():
    """
    8b: Người A (lạ / chưa xác thực) đứng sát sau lưng nhân viên B (hợp lệ), khung chồng nhau IoU ~ 0.60 (> 0.35)
    và IoM ~ 0.75 (> 0.55). Cả hai đang là 2 track riêng -> AI View PHẢI vẽ đủ cả 2 khung, không được ẩn A.
    """
    person_b = TrackedPerson(
        track_id=1,
        bbox=BoundingBox(200, 120, 320, 420, confidence=0.92),
        is_in_roi=True,
        security_display_state="AUTHORIZED",
        face_detected=True,
        face_info=FaceDetectionResult(
            bbox=BoundingBox(230, 130, 290, 200),
            score=0.95,
            matched_code="NV001",
            matched_name="Nguyen Van B",
            is_authorized=True,
            access_checked=True,
        ),
    )
    # A đứng sát sau lưng B (lệch nhẹ 30px = 25% bề rộng, hoặc thấp/cao hơn phía sau): IoU = 0.60 > 0.35, IoM = 0.75 > 0.55
    person_a = TrackedPerson(
        track_id=2,
        bbox=BoundingBox(230, 120, 350, 420, confidence=0.84),
        is_in_roi=True,
        security_display_state="UNKNOWN",
        alert_unknown_sent=True,
    )
    assert person_a.bbox.iou(person_b.bbox) > 0.35
    assert person_a.bbox.intersection_ratio(person_b.bbox) > 0.55

    rendered, items = _drawn_labels_and_positions([person_b, person_a])
    labels = [lbl for lbl, _ in items]
    assert "#1 Nguyen Van B" in labels
    assert "#2 NGUOI LA" in labels
    assert len(labels) == 2

    # Hai nhãn chữ phải được xếp lệch nhau theo trục Y để không đè mất chữ của nhau
    y_positions = [pos[1] for _, pos in items]
    assert abs(y_positions[0] - y_positions[1]) >= 20

    # Khung cảnh báo đỏ của kẻ lạ A phải nổi trên cùng (cạnh phải x=350 mang màu đỏ BGR=(0,0,255))
    assert tuple(rendered[270, 350]) == (0, 0, 255)


def test_8b_smaller_person_behind_larger_foreground_person_high_iom_is_drawn():
    """
    8b: Người A đứng lùi phía sau người B theo phối cảnh camera (khung A nhỏ hơn, nằm gọn phần lớn sau B:
    IoU ~ 0.42 > 0.35, IoM ~ 0.78 > 0.55). Cả 2 khung đều phải hiển thị.
    """
    front_b = TrackedPerson(
        track_id=10,
        bbox=BoundingBox(300, 140, 440, 480, confidence=0.93),
        is_in_roi=True,
        security_display_state="AUTHORIZED",
        face_detected=True,
        face_info=FaceDetectionResult(
            bbox=BoundingBox(340, 150, 400, 220),
            score=0.94,
            matched_code="NV010",
            matched_name="Tran Thi B",
            is_authorized=True,
            access_checked=True,
        ),
    )
    behind_a = TrackedPerson(
        track_id=11,
        bbox=BoundingBox(320, 95, 415, 380, confidence=0.80),
        is_in_roi=True,
        security_display_state="VERIFYING",
    )
    assert behind_a.bbox.iou(front_b.bbox) > 0.35
    assert behind_a.bbox.intersection_ratio(front_b.bbox) > 0.55

    _, items = _drawn_labels_and_positions([front_b, behind_a])
    labels = [lbl for lbl, _ in items]
    assert "#10 Tran Thi B" in labels
    assert "#11 XAC THUC..." in labels


def test_8b_two_distinct_identified_people_overlapping_heavily_both_drawn():
    """Hai người đã xác nhận khuôn mặt là 2 mã khác nhau thì dù chồng khít (IoU > 0.70) vẫn vẽ đủ cả hai."""
    p1 = TrackedPerson(
        track_id=1,
        bbox=BoundingBox(200, 120, 320, 420, confidence=0.92),
        is_in_roi=True,
        security_display_state="AUTHORIZED",
        face_detected=True,
        face_info=FaceDetectionResult(
            bbox=BoundingBox(230, 130, 290, 190),
            score=0.93,
            matched_code="NV001",
            matched_name="Person One",
            is_authorized=True,
            access_checked=True,
        ),
    )
    p2 = TrackedPerson(
        track_id=2,
        bbox=BoundingBox(212, 124, 332, 424, confidence=0.90),
        is_in_roi=True,
        security_display_state="UNAUTHORIZED",
        alert_unauthorized_sent=True,
        face_detected=True,
        face_info=FaceDetectionResult(
            bbox=BoundingBox(242, 134, 302, 194),
            score=0.91,
            matched_code="NV002",
            matched_name="Person Two",
            is_authorized=False,
            access_checked=True,
        ),
    )
    assert p1.bbox.iou(p2.bbox) > 0.70

    _, items = _drawn_labels_and_positions([p1, p2])
    labels = [lbl for lbl, _ in items]
    assert "#1 Person One" in labels
    assert "#2 Person Two KHONG QUYEN" in labels


def test_8b_same_person_duplicate_boxes_are_still_hidden():
    """
    Một người bị sinh 2 khung (cùng track_id, cùng matched_code xác nhận đang chồng nhau, hoặc double-box glitch
    tâm trùng khít) -> chỉ vẽ đúng 1 khung, không vẽ 2 khung cho cùng 1 người.
    """
    # 1) Cùng mã khuôn mặt xác nhận trên 2 khung chồng nhau (vd track cũ + track mới cùng người)
    p_main = TrackedPerson(
        track_id=5,
        bbox=BoundingBox(200, 120, 320, 420, confidence=0.95),
        is_in_roi=True,
        security_display_state="AUTHORIZED",
        face_detected=True,
        face_info=FaceDetectionResult(
            bbox=BoundingBox(230, 130, 290, 190),
            score=0.95,
            matched_code="NV005",
            matched_name="Le Van Nam",
            is_authorized=True,
            access_checked=True,
        ),
    )
    p_same_code_lag = TrackedPerson(
        track_id=6,
        bbox=BoundingBox(235, 125, 355, 425, confidence=0.80),
        is_in_roi=True,
        security_display_state="AUTHORIZED",
        face_detected=True,
        face_info=FaceDetectionResult(
            bbox=BoundingBox(265, 135, 325, 195),
            score=0.88,
            matched_code="NV005",
            matched_name="Le Van Nam",
            is_authorized=True,
            access_checked=True,
        ),
    )
    _, items_same_code = _drawn_labels_and_positions([p_same_code_lag, p_main])
    assert [lbl for lbl, _ in items_same_code] == ["#5 Le Van Nam"]

    # 2) Box kép (double-box glitch) của 1 người chưa nhận diện (tâm gần như trùng khít, IoU ~ 0.78)
    p_box1 = TrackedPerson(
        track_id=20,
        bbox=BoundingBox(200, 120, 320, 420, confidence=0.91),
        is_in_roi=True,
        security_display_state="UNKNOWN",
    )
    p_box2 = TrackedPerson(
        track_id=21,
        bbox=BoundingBox(208, 124, 326, 422, confidence=0.72),
        is_in_roi=True,
        security_display_state="UNKNOWN",
    )
    _, items_glitch = _drawn_labels_and_positions([p_box2, p_box1])
    assert [lbl for lbl, _ in items_glitch] == ["#20 NGUOI LA"]

    # 3) Cùng track_id xuất hiện 2 lần trong danh sách
    p_dup_tid = TrackedPerson(
        track_id=20,
        bbox=BoundingBox(260, 120, 380, 420, confidence=0.70),
        is_in_roi=True,
        security_display_state="UNKNOWN",
    )
    _, items_same_tid = _drawn_labels_and_positions([p_box1, p_dup_tid])
    assert [lbl for lbl, _ in items_same_tid] == ["#20 NGUOI LA"]


def test_8b_inherited_identity_on_second_track_does_not_hide_second_person():
    """
    Nếu track #2 chỉ đang mang danh tính kế thừa tạm (is_inherited_identity=True) khi đứng sát sau track #1,
    không được coi là cùng người xác nhận để ẩn mất khung của track #2.
    """
    p_real = TrackedPerson(
        track_id=1,
        bbox=BoundingBox(200, 120, 320, 420, confidence=0.94),
        is_in_roi=True,
        security_display_state="AUTHORIZED",
        face_detected=True,
        face_info=FaceDetectionResult(
            bbox=BoundingBox(230, 130, 290, 190),
            score=0.94,
            matched_code="NV001",
            matched_name="Real Staff",
            is_authorized=True,
            access_checked=True,
        ),
    )
    p_inherited = TrackedPerson(
        track_id=2,
        bbox=BoundingBox(235, 120, 355, 420, confidence=0.85),
        is_in_roi=True,
        security_display_state="VERIFYING",
        is_inherited_identity=True,
        face_detected=True,
        face_info=FaceDetectionResult(
            bbox=BoundingBox(230, 130, 290, 190),
            score=0.94,
            matched_code="NV001",
            matched_name="Real Staff",
            is_authorized=True,
            access_checked=True,
            is_inherited=True,
        ),
    )
    _, items = _drawn_labels_and_positions([p_real, p_inherited])
    assert len(items) == 2


def test_8b_end_to_end_engine_and_visualizer_keep_both_close_tracks():
    """Tích hợp FrameAnalysisEngine -> FrameVisualizer: 2 người đi sát nhau qua ROI đều được giữ track và vẽ đủ 2 khung."""
    engine = FrameAnalysisEngine()
    roi = [RoiPolygonConfig(label="Cua Lab", vertices=[Point(0.1, 0.1), Point(0.9, 0.1), Point(0.9, 0.9), Point(0.1, 0.9)])]
    bbox_b = BoundingBox(200, 120, 320, 420, confidence=0.92)
    bbox_a = BoundingBox(230, 120, 350, 420, confidence=0.86)  # IoU = 0.60 > 0.35

    engine.associate_face(
        1,
        FaceDetectionResult(
            bbox=BoundingBox(230, 130, 290, 190),
            score=0.95,
            matched_code="NV001",
            matched_name="Nguyen Van B",
            is_authorized=True,
            access_checked=True,
        ),
    )
    active_persons, _, _ = engine.process_frame(
        detected_tracks=[(1, bbox_b), (2, bbox_a)],
        roi_polygons=roi,
        frame_size=(1280, 720),
        camera_code="CAM-01",
        current_time=10.0,
    )
    _, items = _drawn_labels_and_positions(active_persons, only_in_roi=True)
    labels = [lbl for lbl, _ in items]
    assert "#1 Nguyen Van B" in labels
    assert "#2 XAC THUC..." in labels
