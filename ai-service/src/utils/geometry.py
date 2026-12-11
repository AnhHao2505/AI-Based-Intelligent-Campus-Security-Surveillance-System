from typing import List, Optional, Tuple, Any
from ..core.entity import Point

def is_point_in_polygon(point: Point, polygon: List[Point]) -> bool:
    """
    Thuật toán Ray-Casting kiểm tra 1 điểm có nằm trong Polygon tùy ý (kể cả lồi hoặc lõm) hay không.
    """
    if len(polygon) < 3:
        return False

    inside = False
    n = len(polygon)
    x, y = point.x, point.y

    p1 = polygon[0]
    for i in range(1, n + 1):
        p2 = polygon[i % n]
        if y > min(p1.y, p2.y):
            if y <= max(p1.y, p2.y):
                if x <= max(p1.x, p2.x):
                    if p1.y != p2.y:
                        x_inters = (y - p1.y) * (p2.x - p1.x) / (p2.y - p1.y) + p1.x
                    else:
                        x_inters = p1.x
                    if p1.x == p2.x or x <= x_inters:
                        inside = not inside
        p1 = p2

    return inside

def normalize_polygon(polygon_pts: List[Tuple[float, float]], frame_width: int, frame_height: int) -> List[Point]:
    """Chuyển đổi danh sách tọa độ (có thể là tỉ lệ 0..1 hoặc pixel) thành Point pixel chuẩn"""
    result = []
    for x, y in polygon_pts:
        if 0.0 <= x <= 1.0 and 0.0 <= y <= 1.0:
            result.append(Point(x * frame_width, y * frame_height))
        else:
            result.append(Point(float(x), float(y)))
    return result

def scale_point_to_frame(pt: Any, frame_width: int, frame_height: int) -> Point:
    """Co giãn 1 điểm chuẩn hóa về pixel khung hình"""
    if isinstance(pt, Point):
        x, y = pt.x, pt.y
    elif isinstance(pt, dict):
        x, y = float(pt.get("x", 0.0)), float(pt.get("y", 0.0))
    elif isinstance(pt, (tuple, list)) and len(pt) >= 2:
        x, y = float(pt[0]), float(pt[1])
    else:
        return Point(0.0, 0.0)

    if 0.0 <= x <= 1.0 and 0.0 <= y <= 1.0 and frame_width > 1 and frame_height > 1:
        return Point(x * frame_width, y * frame_height)
    return Point(x, y)

def scale_polygon_to_frame(points: List[Any], frame_width: int, frame_height: int) -> List[Point]:
    """
    Chuẩn hóa và co giãn danh sách đỉnh đa giác (Point, Dict, Tuple)
    về đúng tọa độ pixel trên kích thước khung hình (frame_width, frame_height).
    """
    if not points:
        return []

    result: List[Point] = []
    for pt in points:
        result.append(scale_point_to_frame(pt, frame_width, frame_height))

    return result

def normalize_to_unit(x: float, y: float, ref_width: int, ref_height: int) -> Tuple[float, float]:
    """Chuyển đổi tọa độ pixel về khoảng [0.0, 1.0] dựa trên kích thước tham chiếu"""
    if ref_width <= 0 or ref_height <= 0:
        return (x, y)
    nx = max(0.0, min(1.0, x / ref_width))
    ny = max(0.0, min(1.0, y / ref_height))
    return (round(nx, 4), round(ny, 4))


def normalize_polygon_to_unit(
    points: List[Any],
    reference_width: int = 1920,
    reference_height: int = 1080
) -> List[Point]:
    """
    Chuẩn hóa danh sách tọa độ đỉnh đa giác về khoảng [0.0, 1.0].
    - Nếu các điểm đã ở khoảng [0.0, 1.0], giữ nguyên.
    - Nếu các điểm là pixel (x > 1.0 hoặc y > 1.0), chia cho reference_width / reference_height.
    """
    if not points:
        return []

    ref_w = float(reference_width if reference_width and reference_width > 0 else 1920)
    ref_h = float(reference_height if reference_height and reference_height > 0 else 1080)

    extracted = []
    has_pixel_coords = False
    for pt in points:
        if isinstance(pt, Point):
            x, y = pt.x, pt.y
        elif isinstance(pt, dict):
            x, y = float(pt.get("x", 0.0)), float(pt.get("y", 0.0))
        elif isinstance(pt, (tuple, list)) and len(pt) >= 2:
            x, y = float(pt[0]), float(pt[1])
        else:
            continue
        if x > 1.0 or y > 1.0:
            has_pixel_coords = True
        extracted.append((x, y))

    normalized: List[Point] = []
    for x, y in extracted:
        if has_pixel_coords:
            nx = max(0.0, min(1.0, x / ref_w))
            ny = max(0.0, min(1.0, y / ref_h))
            normalized.append(Point(round(nx, 4), round(ny, 4)))
        else:
            normalized.append(Point(round(max(0.0, min(1.0, x)), 4), round(max(0.0, min(1.0, y)), 4)))

    return normalized



# ----------------------------------------------------------------------
# G1 (TH8): hình học đoạn thẳng - polygon (thuần Python, không dùng OpenCV)
# ----------------------------------------------------------------------
_EPS = 1e-9


def _cross(ox: float, oy: float, ax: float, ay: float, bx: float, by: float) -> float:
    return (ax - ox) * (by - oy) - (ay - oy) * (bx - ox)


def _segment_param_on_edge(p: Point, q: Point, a: Point, b: Point) -> List[float]:
    """
    Các tham số t trong [0, 1] trên đoạn p->q tại đó p->q gặp cạnh a->b (kể cả chạm đầu mút).
    Hai đoạn cùng phương và chồng lên nhau -> trả hai đầu của phần chồng.
    """
    rx, ry = q.x - p.x, q.y - p.y
    sx, sy = b.x - a.x, b.y - a.y
    denom = rx * sy - ry * sx
    qpx, qpy = a.x - p.x, a.y - p.y
    if abs(denom) < _EPS:
        if abs(qpx * ry - qpy * rx) > _EPS:
            return []  # song song, không cùng đường thẳng
        rr = rx * rx + ry * ry
        if rr < _EPS:
            return []
        t0 = (qpx * rx + qpy * ry) / rr
        t1 = t0 + (sx * rx + sy * ry) / rr
        lo, hi = max(0.0, min(t0, t1)), min(1.0, max(t0, t1))
        return [lo, hi] if lo <= hi + _EPS else []
    t = (qpx * sy - qpy * sx) / denom
    u = (qpx * ry - qpy * rx) / denom
    if -_EPS <= t <= 1.0 + _EPS and -_EPS <= u <= 1.0 + _EPS:
        return [min(1.0, max(0.0, t))]
    return []


def segment_polygon_intersections(p: Point, q: Point, polygon: List[Point]) -> List[Tuple[float, int]]:
    """Danh sách (t, chỉ số cạnh) nơi đoạn p->q gặp các cạnh polygon, sắp theo t tăng dần. Cạnh i nối đỉnh i -> i+1."""
    n = len(polygon)
    if n < 3:
        return []
    hits: List[Tuple[float, int]] = []
    for i in range(n):
        for t in _segment_param_on_edge(p, q, polygon[i], polygon[(i + 1) % n]):
            hits.append((t, i))
    hits.sort(key=lambda h: (h[0], h[1]))
    return hits


def _point_at(p: Point, q: Point, t: float) -> Point:
    return Point(p.x + (q.x - p.x) * t, p.y + (q.y - p.y) * t)


def segment_passes_through_polygon(p: Point, q: Point, polygon: List[Point]) -> bool:
    """
    Cả p và q đều NGOÀI polygon nhưng đoạn p->q đi xuyên qua phần trong của polygon (vào rồi ra trong cùng một bước).
    Chỉ chạm cạnh / chạm đỉnh (không đi vào trong) -> False.
    """
    if len(polygon) < 3 or is_point_in_polygon(p, polygon) or is_point_in_polygon(q, polygon):
        return False
    ts = sorted({round(t, 9) for t, _ in segment_polygon_intersections(p, q, polygon)})
    for t_a, t_b in zip(ts, ts[1:]):
        if t_b - t_a < 1e-6:
            continue
        if is_point_in_polygon(_point_at(p, q, (t_a + t_b) / 2.0), polygon):
            return True
    return False


def interior_point_of_crossing(p: Point, q: Point, polygon: List[Point]) -> Optional[Point]:
    """Điểm giữa đoạn nằm trong polygon của bước p->q đi xuyên qua (None nếu không xuyên qua)."""
    ts = sorted({round(t, 9) for t, _ in segment_polygon_intersections(p, q, polygon)})
    for t_a, t_b in zip(ts, ts[1:]):
        if t_b - t_a < 1e-6:
            continue
        mid = _point_at(p, q, (t_a + t_b) / 2.0)
        if is_point_in_polygon(mid, polygon):
            return mid
    return None


def boundary_edge_between(inside: Point, outside: Point, polygon: List[Point]) -> Optional[int]:
    """
    Cạnh polygon mà bước giữa một điểm TRONG và một điểm NGOÀI đi qua (cạnh gần điểm trong nhất: là cạnh vừa vào /
    vừa ra). Không xác định được -> None.
    """
    hits = segment_polygon_intersections(inside, outside, polygon)
    if not hits:
        return None
    return hits[0][1]
