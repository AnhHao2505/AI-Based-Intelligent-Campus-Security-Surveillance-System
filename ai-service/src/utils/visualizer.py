import cv2
import numpy as np
import unicodedata
import re
from typing import List, Optional, Any, Union
from ..core.entity import TrackedPerson, Point, RoiPolygonConfig

def remove_vietnamese_accents(text: str) -> str:
    """Chuyen doi chuoi tieng Viet co dau sang khong dau de ve bang cv2.putText (tranh loi font ASCII)"""
    if not text:
        return ""
    text = re.sub(r'[đĐ]', lambda m: 'd' if m.group() == 'đ' else 'D', text)
    nfd = unicodedata.normalize('NFD', text)
    return ''.join(c for c in nfd if unicodedata.category(c) != 'Mn')

class FrameVisualizer:
    """Tiện ích vẽ bounding box, track ID, polygon ROI, thông tin khuôn mặt và cảnh báo lên khung hình"""

    @staticmethod
    def draw_tailgating_link(frame: np.ndarray, suspect_bbox, lead_bbox, mark_lead: bool = False) -> np.ndarray:
        """Đường nét đứt từ tâm người bị nghi trà trộn tới tâm người dẫn; mark_lead: chấm tròn ở đầu người dẫn (ảnh bằng chứng)."""
        if frame is None or suspect_bbox is None or lead_bbox is None:
            return frame
        ax1, ay1, ax2, ay2 = suspect_bbox.to_int_xyxy()
        bx1, by1, bx2, by2 = lead_bbox.to_int_xyxy()
        p1 = (int((ax1 + ax2) / 2), int((ay1 + ay2) / 2))
        p2 = (int((bx1 + bx2) / 2), int((by1 + by2) / 2))
        dist = int(((p2[0] - p1[0]) ** 2 + (p2[1] - p1[1]) ** 2) ** 0.5)
        if dist > 4:
            step = 14
            for start_d in range(0, dist, step):
                t0 = start_d / dist
                t1 = min(1.0, (start_d + 8) / dist)
                q0 = (int(p1[0] + (p2[0] - p1[0]) * t0), int(p1[1] + (p2[1] - p1[1]) * t0))
                q1 = (int(p1[0] + (p2[0] - p1[0]) * t1), int(p1[1] + (p2[1] - p1[1]) * t1))
                cv2.line(frame, q0, q1, (0, 61, 255), 2, cv2.LINE_AA)
        if mark_lead:
            cv2.circle(frame, p2, 7, (0, 61, 255), -1, cv2.LINE_AA)
            cv2.circle(frame, p2, 7, (255, 255, 255), 2, cv2.LINE_AA)
        return frame

    @staticmethod
    def draw_roi(
        frame: np.ndarray,
        roi_polygon: Optional[Union[List[Point], List[Any], RoiPolygonConfig]] = None,
        color=(0, 0, 255),
        thickness=2,
        label: Optional[str] = None,
        draw_label: bool = False
    ) -> np.ndarray:
        if not roi_polygon:
            return frame

        h, w = frame.shape[:2]

        pts_list: List[Point] = []
        poly_label = label

        if isinstance(roi_polygon, RoiPolygonConfig):
            pts_list = roi_polygon.vertices
            if not poly_label:
                poly_label = roi_polygon.label
        elif isinstance(roi_polygon, dict):
            raw_vertices = roi_polygon.get("vertices", [])
            for item in raw_vertices:
                if isinstance(item, Point):
                    pts_list.append(item)
                elif isinstance(item, dict):
                    pts_list.append(Point(float(item.get("x", 0.0)), float(item.get("y", 0.0))))
                elif isinstance(item, (tuple, list)) and len(item) >= 2:
                    pts_list.append(Point(float(item[0]), float(item[1])))
            if not poly_label:
                poly_label = roi_polygon.get("label", "")
        elif isinstance(roi_polygon, (list, tuple)):
            for item in roi_polygon:
                if isinstance(item, Point):
                    pts_list.append(item)
                elif isinstance(item, dict):
                    pts_list.append(Point(float(item.get("x", 0.0)), float(item.get("y", 0.0))))
                elif isinstance(item, (tuple, list)) and len(item) >= 2:
                    pts_list.append(Point(float(item[0]), float(item[1])))

        if len(pts_list) < 3:
            return frame

        pixel_pts = []
        for p in pts_list:
            if 0.0 <= p.x <= 1.0 and 0.0 <= p.y <= 1.0 and w > 1 and h > 1:
                px = int(round(p.x * w))
                py = int(round(p.y * h))
            else:
                px = int(round(p.x))
                py = int(round(p.y))
            pixel_pts.append([px, py])

        pts = np.array(pixel_pts, np.int32).reshape((-1, 1, 2))

        # Chỉ vẽ đường viền đa giác đỏ (tối giản, sắc nét, không che khuất khung hình)
        roi_thickness = max(2, int(round(w / 600.0)))
        cv2.polylines(frame, [pts], isClosed=True, color=color, thickness=roi_thickness)

        if not draw_label or not poly_label:
            return frame

        first_pt = pixel_pts[0]
        text_label = remove_vietnamese_accents(poly_label)
        font_scale = max(0.60, min(w / 1400.0, 1.2))
        font_thickness = max(2, int(round(font_scale * 1.6)))
        (tw, th), baseline = cv2.getTextSize(text_label, cv2.FONT_HERSHEY_SIMPLEX, font_scale, font_thickness)

        rx = max(6, min(w - tw - 16, first_pt[0]))
        ry = max(th + 12, first_pt[1] - 8)

        cv2.rectangle(frame, (rx - 5, ry - th - 6), (rx + tw + 7, ry + 4), (20, 20, 20), -1)
        cv2.rectangle(frame, (rx - 5, ry - th - 6), (rx + tw + 7, ry + 4), color, 2)
        cv2.putText(
            frame,
            text_label,
            (rx + 2, ry - 2),
            cv2.FONT_HERSHEY_SIMPLEX,
            font_scale,
            (255, 255, 255),
            font_thickness,
            cv2.LINE_AA
        )
        return frame

    @staticmethod
    def draw_multiple_rois(
        frame: np.ndarray,
        polygons: Optional[List[Any]] = None,
        thickness=2,
        draw_label: bool = False
    ) -> np.ndarray:
        if not polygons:
            return frame

        for poly in polygons:
            # Đường viền đa giác màu đỏ (0, 0, 255), ẩn hoàn toàn nhãn chữ
            FrameVisualizer.draw_roi(frame, poly, color=(0, 0, 255), thickness=thickness, draw_label=draw_label)

        return frame

    @staticmethod
    def _confirmed_identity_code(person: TrackedPerson) -> Optional[str]:
        """Mã người đã xác nhận bằng khuôn mặt trên chính track này (không tính danh tính kế thừa tạm)."""
        if not (person.face_detected and person.face_info and person.face_info.matched_code):
            return None
        if getattr(person, "is_inherited_identity", False) or getattr(person.face_info, "is_inherited", False):
            return None
        return person.face_info.matched_code

    @staticmethod
    def _should_draw_person(person: TrackedPerson, only_in_roi: bool) -> bool:
        if not getattr(person, "is_currently_visible", True):
            return False
        if only_in_roi and not person.is_in_roi:
            has_violation = (
                person.alert_unauthorized_sent
                or getattr(person, "alert_unknown_sent", False)
                or getattr(person, "alert_after_hours_sent", False)
                or getattr(person, "liveness_flagged", False)
            )
            if not has_violation:
                return False
        return True

    # Hai khung SPOOF coi là CÙNG một vụ giả mạo khi khung nhỏ nằm gần trọn trong khung lớn (IoM >= ngưỡng)
    SPOOF_NESTED_BOX_IOM = 0.8

    @staticmethod
    def _is_spoof_box(p: TrackedPerson) -> bool:
        return bool(getattr(p, "liveness_flagged", False)) or getattr(p, "security_display_state", "NEUTRAL") == "SPOOF"

    @staticmethod
    def _is_nested_spoof_pair(a: TrackedPerson, b: TrackedPerson) -> bool:
        """
        Giơ ảnh in trước camera làm detector sinh 2 track: người cầm ảnh và người trong ảnh (khung nhỏ nằm lọt trong
        khung lớn), cả hai cùng bị gắn cờ SPOOF -> chỉ vẽ 1 khung. Hai khung SPOOF rời nhau (2 vụ riêng) vẫn vẽ đủ.
        """
        if not (FrameVisualizer._is_spoof_box(a) and FrameVisualizer._is_spoof_box(b)):
            return False
        return a.bbox.intersection_ratio(b.bbox) >= FrameVisualizer.SPOOF_NESTED_BOX_IOM

    @staticmethod
    def _is_same_person_box(cand: TrackedPerson, chosen: TrackedPerson) -> bool:
        """
        8b: Chỉ ẩn khung chồng nhau khi hai khung thực sự thuộc CÙNG một người:
        - Cùng track_id hợp lệ (>= 0); hoặc
        - Cùng mã khuôn mặt đã xác nhận trên hai khung chồng lên nhau (IoU > 0.35 hoặc IoM > 0.55); hoặc
        - Không phải hai mã người khác nhau và hai khung trùng khít kiểu box kép detector sinh cho 1 người.
        Hai người khác nhau đứng sát / luồn sau lưng nhau (2 track riêng, dù chồng lấn > 35%) vẫn vẽ đủ cả hai.
        """
        if cand.track_id >= 0 and cand.track_id == chosen.track_id:
            return True

        if FrameVisualizer._is_nested_spoof_pair(cand, chosen):
            return True

        cand_code = FrameVisualizer._confirmed_identity_code(cand)
        chosen_code = FrameVisualizer._confirmed_identity_code(chosen)
        if cand_code and chosen_code:
            if cand_code != chosen_code:
                return False
            return cand.bbox.iou(chosen.bbox) > 0.35 or cand.bbox.intersection_ratio(chosen.bbox) > 0.55

        return cand.bbox.is_double_box_glitch(chosen.bbox)

    @staticmethod
    def _effective_display_state(p: TrackedPerson) -> str:
        is_identified = bool(p.face_detected and p.face_info and p.face_info.matched_code)
        is_authorized = bool(is_identified and p.face_info.is_authorized)
        is_after_hours = getattr(p, "alert_after_hours_sent", False)
        is_unauthorized = bool(p.alert_unauthorized_sent or (is_identified and not p.face_info.is_authorized))
        state = getattr(p, "security_display_state", "NEUTRAL")
        if state == "NEUTRAL" and p.is_in_roi:
            if is_after_hours:
                state = "INTRUSION"
            elif is_authorized:
                state = "AUTHORIZED"
            elif is_unauthorized:
                state = "UNAUTHORIZED"
            else:
                state = "UNKNOWN"
        return state

    @staticmethod
    def _paint_layer_priority(p: TrackedPerson) -> int:
        """Thứ tự vẽ từ nền ra trước: khung cảnh báo (đỏ/cam) luôn vẽ sau để không bị khung xanh/xám đè khuất."""
        if getattr(p, "liveness_flagged", False) or getattr(p, "tailgating_active", False):
            return 3
        state = FrameVisualizer._effective_display_state(p)
        if state in ("UNAUTHORIZED", "INTRUSION", "UNKNOWN", "SPOOF", "TAILGATING"):
            return 3
        if state == "VERIFYING":
            return 2
        if state == "AUTHORIZED":
            return 1
        return 0

    @staticmethod
    def _resolve_badge_y(
        x1: int,
        y1: int,
        badge_w: int,
        badge_h: int,
        frame_w: int,
        frame_h: int,
        placed_badges: List[tuple],
    ) -> int:
        """Xếp chồng nhãn chữ khi hai người đứng sát/chồng nhau để nhãn người sau không đè mất tên người trước."""
        badge_x2 = min(frame_w, x1 + badge_w)
        badge_y1 = max(0, y1 - badge_h) if (y1 - badge_h >= 0) else y1

        def _collides(cand_y1: int):
            cand_y2 = cand_y1 + badge_h
            for bx1, by1, bx2, by2 in placed_badges:
                if x1 < bx2 and badge_x2 > bx1 and cand_y1 < by2 and cand_y2 > by1:
                    return (bx1, by1, bx2, by2)
            return None

        hit = _collides(badge_y1)
        if hit is not None:
            # Thử xếp lên phía trên nhãn đang chiếm chỗ; nếu chạm mép trên ảnh thì xếp xuống dưới
            for _ in range(len(placed_badges) + 1):
                up_y1 = hit[1] - badge_h - 2
                if up_y1 >= 0:
                    badge_y1 = up_y1
                    hit = _collides(badge_y1)
                    if hit is None:
                        break
                else:
                    break
            if hit is not None:
                for _ in range(len(placed_badges) + 1):
                    down_y1 = hit[3] + 2
                    if down_y1 + badge_h <= frame_h:
                        badge_y1 = down_y1
                        hit = _collides(badge_y1)
                        if hit is None:
                            break
                    else:
                        break

        placed_badges.append((x1, badge_y1, badge_x2, badge_y1 + badge_h))
        return badge_y1

    @staticmethod
    def draw_tracked_persons(
        frame: np.ndarray,
        persons: List[TrackedPerson],
        only_in_roi: bool = False
    ) -> np.ndarray:
        h, w = frame.shape[:2]
        # Kích thước chữ và nét vẽ thích ứng theo độ phân giải khung hình (to, rõ, dễ nhìn)
        font_scale = max(0.65, min(w / 1400.0, 1.4))
        font_thickness = max(2, int(round(font_scale * 1.8)))
        box_thickness = max(2, int(round(w / 500.0)))

        # Khử trùng lặp trước khi vẽ (8b): chỉ ẩn khi hai khung là CÙNG một người, giữ đủ khung của người khác
        visible_candidates = [
            p for p in persons
            if FrameVisualizer._should_draw_person(p, only_in_roi)
        ]
        visible_candidates.sort(
            key=lambda p: (
                1 if (p.face_detected and p.face_info and p.face_info.matched_code) else 0,
                1 if (p.alert_unauthorized_sent or getattr(p, "alert_unknown_sent", False) or getattr(p, "alert_after_hours_sent", False)) else 0,
                1 if p.is_in_roi else 0,
                getattr(p.bbox, "confidence", 1.0)
            ),
            reverse=True
        )

        deduped_persons = []
        for cand in visible_candidates:
            dup_idx = next(
                (i for i, chosen in enumerate(deduped_persons) if FrameVisualizer._is_same_person_box(cand, chosen)),
                None,
            )
            if dup_idx is None:
                deduped_persons.append(cand)
            elif (
                FrameVisualizer._is_nested_spoof_pair(cand, deduped_persons[dup_idx])
                and cand.bbox.area > deduped_persons[dup_idx].bbox.area
            ):
                # Cặp SPOOF lồng nhau: giữ khung lớn bao trọn cả người cầm ảnh lẫn ảnh
                deduped_persons[dup_idx] = cand

        deduped_persons.sort(key=FrameVisualizer._paint_layer_priority)
        placed_badges: List[tuple] = []

        # Vẽ đường nối nét đứt mảnh giữa người bám đuôi và người dẫn đầu phía trước (nếu cả 2 còn trong frame)
        drawn_by_tid = {p.track_id: p for p in deduped_persons if p.track_id >= 0}
        for p in deduped_persons:
            front_tid = getattr(p, "tailgating_front_track_id", None)
            if getattr(p, "tailgating_active", False) and front_tid is not None and front_tid in drawn_by_tid:
                FrameVisualizer.draw_tailgating_link(frame, p.bbox, drawn_by_tid[front_tid].bbox)

        for p in deduped_persons:
            x1, y1, x2, y2 = p.bbox.to_int_xyxy()

            # Xác định các trạng thái nhận diện & phân quyền
            is_identified = bool(p.face_detected and p.face_info and p.face_info.matched_code)
            matched_name = p.face_info.matched_name if (is_identified and p.face_info.matched_name) else None

            # Quy tắc màu và nhãn theo security_display_state (Sticky Security State):
            state = FrameVisualizer._effective_display_state(p)

            # Nhãn ngắn tiếng Anh: màu khung đã thể hiện trạng thái, chữ gọn rõ để đọc trên AI Stream.
            id_prefix = f"#{p.track_id}"
            obj_type = getattr(p, "object_type", "person")
            short_name = matched_name or (p.face_info.matched_code if is_identified else None)
            if short_name and len(short_name) > 18:
                short_name = short_name[:17] + "."
            who = f"{id_prefix} {short_name}" if short_name else id_prefix
            if state == "NEUTRAL":
                box_color = (184, 163, 148)  # Xám mát nhạt (ngoài ROI, chưa vào)
                label = f"{id_prefix} ANIMAL" if obj_type == "animal" else who
            elif state == "ANIMAL":
                box_color = (212, 182, 6)  # Xanh Cyan ngọc: Động vật xâm nhập ROI
                label = f"{id_prefix} ANIMAL"
            elif state == "VERIFYING":
                box_color = (0, 165, 255)  # Vàng cam (vừa chạm ROI, đang quét mặt / chờ backend xét quyền)
                label = f"{who} ..." if is_identified else f"{id_prefix} VERIFY"
            elif state == "AUTHORIZED":
                box_color = (0, 255, 0)  # Xanh lá: Hợp lệ
                label = who if short_name else f"{id_prefix} AUTH"
            elif state == "UNAUTHORIZED":
                box_color = (0, 0, 255)  # Đỏ: Vi phạm không có quyền
                label = f"{who} UNAUTH"
            elif state == "INTRUSION":
                box_color = (0, 0, 255)  # Đỏ: Đột nhập ngoài giờ
                label = f"{who} INTRUSION"
            elif state == "SPOOF":
                box_color = (127, 0, 255)  # Hồng đỏ Neon: Giả mạo khuôn mặt (ảnh in)
                label = f"{id_prefix} SPOOF"
            elif state == "TAILGATING":
                box_color = (0, 61, 255)  # Cam đỏ rực: Bám đuôi / trà trộn
                label = f"{id_prefix} TAILGATE"
            else:  # UNKNOWN
                box_color = (0, 0, 255)  # Đỏ: Người lạ trong ROI
                label = f"{id_prefix} UNKNOWN"

            # Lớp chống giả mạo (liveness)
            # Chỉ hiện SPOOF khi track đã bị khoá (FACE_LIVENESS_SPOOF_FRAMES frame ảnh in liên tiếp). Kết luận ảnh in
            # của 1 frame lẻ (mặt nghiêng / thiếu sáng) không vẽ lên khung, tránh nhãn nhảy UNKNOWN -> SPOOF? -> UNKNOWN
            lv_flagged = bool(getattr(p, "liveness_flagged", False))
            if lv_flagged and not is_identified:
                box_color = (127, 0, 255)
                label = f"{id_prefix} SPOOF"
            elif lv_flagged:
                label = f"{label} SPOOF?"
            elif getattr(p, "liveness_pending_since", None) is not None and not is_identified and state == "VERIFYING":
                # Đang chờ xác minh người thật (nghi ảnh giả mạo / mặt quá nhỏ): hiện SPOOF_CHECKING thay cho VERIFY
                label = f"{id_prefix} SPOOF_CHECKING"

            # Lớp bám đuôi / trà trộn (TAILGATE)
            if getattr(p, "tailgating_active", False) and not lv_flagged and state != "TAILGATING":
                if state in ("NEUTRAL", "VERIFYING", "UNKNOWN"):
                    box_color = (0, 61, 255)
                    label = f"{id_prefix} TAILGATE"
                elif state != "AUTHORIZED":
                    label = f"{label} [TAILGATE]"

            label = remove_vietnamese_accents(label)

            # Vẽ bounding box chính
            cv2.rectangle(frame, (x1, y1), (x2, y2), box_color, box_thickness)

            # Vẽ 4 góc định vị (Corner Target Accents) tạo hiệu ứng OSD chuyên nghiệp
            corner_len = max(14, int(min(x2 - x1, y2 - y1) * 0.15))
            accent_thickness = box_thickness + 2
            cv2.line(frame, (x1, y1), (x1 + corner_len, y1), box_color, accent_thickness)
            cv2.line(frame, (x1, y1), (x1, y1 + corner_len), box_color, accent_thickness)
            cv2.line(frame, (x2, y1), (x2 - corner_len, y1), box_color, accent_thickness)
            cv2.line(frame, (x2, y1), (x2, y1 + corner_len), box_color, accent_thickness)
            cv2.line(frame, (x1, y2), (x1 + corner_len, y2), box_color, accent_thickness)
            cv2.line(frame, (x1, y2), (x1, y2 - corner_len), box_color, accent_thickness)
            cv2.line(frame, (x2, y2), (x2 - corner_len, y2), box_color, accent_thickness)
            cv2.line(frame, (x2, y2), (x2, y2 - corner_len), box_color, accent_thickness)

            (tw, th), baseline = cv2.getTextSize(label, cv2.FONT_HERSHEY_SIMPLEX, font_scale, font_thickness)
            badge_h = th + baseline + 12
            badge_w = tw + 16

            badge_y1 = FrameVisualizer._resolve_badge_y(x1, y1, badge_w, badge_h, w, h, placed_badges)
            badge_y2 = badge_y1 + badge_h
            badge_x2 = min(w, x1 + badge_w)

            # Nền badge chữ nhật đặc với viền trắng tương phản cao
            cv2.rectangle(frame, (x1, badge_y1), (badge_x2, badge_y2), box_color, -1)
            cv2.rectangle(frame, (x1, badge_y1), (badge_x2, badge_y2), (255, 255, 255), 1)

            # Màu chữ: Chữ đen trên nền sáng (xanh lá, xám mát, cyan), chữ trắng trên nền tối/nổi
            text_color = (0, 0, 0) if box_color in ((0, 255, 0), (184, 163, 148), (212, 182, 6)) else (255, 255, 255)
            cv2.putText(
                frame,
                label,
                (x1 + 8, badge_y1 + th + 4),
                cv2.FONT_HERSHEY_SIMPLEX,
                font_scale,
                text_color,
                font_thickness,
                cv2.LINE_AA
            )

        return frame

    @staticmethod
    def draw_fast_pass_markers(
        frame: np.ndarray,
        markers: List[Any],
        color=(12, 88, 234),
        label="Lost track before finish verifying"
    ) -> np.ndarray:
        """G1-a: khung đỏ tại vị trí bằng chứng của lượt mất dấu (marker["bbox"])."""
        if not markers:
            return frame
        h, w = frame.shape[:2]
        font_scale = max(0.55, min(w / 1500.0, 1.2))
        font_thickness = max(2, int(round(font_scale * 1.8)))
        box_thickness = max(2, int(round(w / 500.0)))
        text = remove_vietnamese_accents(label)
        for marker in markers:
            box = marker.get("bbox") if isinstance(marker, dict) else None
            if box is None:
                continue
            x1, y1, x2, y2 = box.to_int_xyxy()
            x1, x2 = max(0, min(w - 1, x1)), max(0, min(w - 1, x2))
            y1, y2 = max(0, min(h - 1, y1)), max(0, min(h - 1, y2))
            cv2.rectangle(frame, (x1, y1), (x2, y2), color, box_thickness)

            (tw, th), baseline = cv2.getTextSize(text, cv2.FONT_HERSHEY_SIMPLEX, font_scale, font_thickness)
            badge_h = th + baseline + 10
            # Nhãn đặt phía TRÊN khung như nhãn track; sát mép trên ảnh thì đặt vào trong khung
            badge_y1 = y1 - badge_h if y1 - badge_h >= 0 else y1
            x1 = max(0, min(x1, w - tw - 14))
            badge_x2 = min(w, x1 + tw + 14)
            cv2.rectangle(frame, (x1, badge_y1), (badge_x2, badge_y1 + badge_h), color, -1)
            cv2.rectangle(frame, (x1, badge_y1), (badge_x2, badge_y1 + badge_h), (255, 255, 255), 1)
            cv2.putText(
                frame,
                text,
                (x1 + 7, badge_y1 + th + 4),
                cv2.FONT_HERSHEY_SIMPLEX,
                font_scale,
                (255, 255, 255),
                font_thickness,
                cv2.LINE_AA
            )
        return frame

    @staticmethod
    def draw_motion_boxes(
        frame: np.ndarray,
        motion_boxes: List[Any],
        color=(22, 204, 132),
        thickness=2,
        label="SUSPICIOUS_OBJECT"
    ) -> np.ndarray:
        if not motion_boxes:
            return frame

        h, w = frame.shape[:2]
        font_scale = max(0.60, min(w / 1400.0, 1.3))
        font_thickness = max(2, int(round(font_scale * 1.8)))
        box_thickness = max(2, int(round(w / 550.0)))

        label = remove_vietnamese_accents(label)
        for box in motion_boxes:
            x1, y1, x2, y2 = box.to_int_xyxy()
            cv2.rectangle(frame, (x1, y1), (x2, y2), color, box_thickness)

            (tw, th), baseline = cv2.getTextSize(label, cv2.FONT_HERSHEY_SIMPLEX, font_scale, font_thickness)
            badge_h = th + baseline + 10
            badge_w = tw + 14

            badge_y1 = max(0, y1 - badge_h) if (y1 - badge_h >= 0) else y1
            badge_y2 = badge_y1 + badge_h
            badge_x2 = min(w, x1 + badge_w)

            cv2.rectangle(frame, (x1, badge_y1), (badge_x2, badge_y2), color, -1)
            cv2.rectangle(frame, (x1, badge_y1), (badge_x2, badge_y2), (255, 255, 255), 1)
            text_color = (0, 0, 0) if (0.114 * color[0] + 0.587 * color[1] + 0.299 * color[2]) > 150 else (255, 255, 255)
            cv2.putText(
                frame,
                label,
                (x1 + 7, badge_y1 + th + 3),
                cv2.FONT_HERSHEY_SIMPLEX,
                font_scale,
                text_color,
                font_thickness,
                cv2.LINE_AA
            )
        return frame

    @staticmethod
    def draw_all_rois(
        frame: np.ndarray,
        polygons: Optional[List[Any]] = None,
        thickness=2
    ) -> np.ndarray:
        if polygons:
            frame = FrameVisualizer.draw_multiple_rois(frame, polygons, thickness=thickness)
        return frame
