"""
Đo lớp chống giả mạo bằng ảnh in (src/core/face_liveness.py) trên ảnh / video / camera thật. CHỈ ĐỌC, không ghi DB.

Mỗi khuôn mặt SCRFD tìm thấy được chấm bằng cả 2 lớp, in ra:
  mặt (px) | độ màu da | độ màu cảnh | điểm "thật" MiniFASNet | kết luận
và cuối mỗi nguồn là bảng tóm tắt (min / trung vị / max) để chỉnh ngưỡng trong .env:
  FACE_LIVENESS_GRAY_FACE_MAX_CHROMA  - phải nằm GIỮA độ màu da của ảnh in xám (thấp) và mặt thật (cao)
  FACE_LIVENESS_SCENE_MIN_CHROMA      - dưới mức độ màu cảnh ban ngày, trên mức của khung hình hồng ngoại
  FACE_LIVENESS_MODEL_THRESHOLD       - giữa điểm "thật" của ảnh in và của mặt thật

Nên quay riêng từng loại để so: mặt thật, ảnh in đen trắng, ảnh in màu; ở 1 m, 2 m, 3 m.

Chạy từ thư mục ai-service:
  python tools/eval_liveness.py that.mp4 in_xam.mp4 in_mau.mp4 --every 5
  python tools/eval_liveness.py anh1.jpg anh2.png
  python tools/eval_liveness.py --source rtsp://user:pass@ip:554/stream --seconds 30 --label in_xam
  python tools/eval_liveness.py in_xam.mp4 --save-dir out_frames      # lưu frame có vẽ kết luận
"""
import argparse
import os
import sys
import time
from typing import Dict, List, Optional

import numpy as np

AI_SERVICE_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, AI_SERVICE_DIR)

import cv2  # noqa: E402

from src.core.face_detector import FaceDetector  # noqa: E402
from src.core.face_liveness import FaceLivenessChecker, VERDICT_LIVE, VERDICT_SPOOF  # noqa: E402

IMAGE_EXTS = {".jpg", ".jpeg", ".png", ".bmp", ".webp"}
_COLORS = {VERDICT_LIVE: (0, 200, 0), VERDICT_SPOOF: (0, 0, 255)}


class Stats:
    def __init__(self, label: str):
        self.label = label
        self.verdicts: Dict[str, int] = {}
        self.face_chroma: List[float] = []
        self.scene_chroma: List[float] = []
        self.model_scores: List[float] = []
        self.ms: List[float] = []

    def add(self, res) -> None:
        self.verdicts[res.verdict] = self.verdicts.get(res.verdict, 0) + 1
        if res.face_chroma is not None:
            self.face_chroma.append(res.face_chroma)
        if res.scene_chroma is not None:
            self.scene_chroma.append(res.scene_chroma)
        if res.model_live_score is not None:
            self.model_scores.append(res.model_live_score)
        self.ms.append(res.elapsed_ms)

    @staticmethod
    def _fmt(values: List[float], digits: int) -> str:
        if not values:
            return "-"
        a = np.asarray(values)
        return f"{a.min():.{digits}f} / {np.median(a):.{digits}f} / {a.max():.{digits}f}  (n={len(a)})"

    def print_summary(self) -> None:
        total = sum(self.verdicts.values())
        print(f"\n=== {self.label}: {total} lượt mặt ===")
        for v in sorted(self.verdicts):
            print(f"  {v:<8} {self.verdicts[v]:>5}  ({self.verdicts[v] / max(total, 1):.0%})")
        print(f"  Độ màu da     min/trung vị/max: {self._fmt(self.face_chroma, 1)}")
        print(f"  Độ màu cảnh   min/trung vị/max: {self._fmt(self.scene_chroma, 1)}")
        print(f"  Điểm 'thật'   min/trung vị/max: {self._fmt(self.model_scores, 3)}")
        print(f"  Thời gian (ms) min/trung vị/max: {self._fmt(self.ms, 2)}")


def _fmt_opt(value: Optional[float], digits: int) -> str:
    return f"{value:.{digits}f}" if value is not None else "-"


def process_frame(frame, detector, checker, stats: Stats, tag: str, save_dir: Optional[str]) -> None:
    faces = detector.detect_in_image(frame)
    if not faces:
        print(f"{tag:<28} (không thấy mặt)")
        return
    annotated = frame.copy() if save_dir else None
    for face in faces:
        x1, y1, x2, y2 = face.bbox.to_xyxy()
        res = checker.check(frame, (x1, y1, x2, y2), face.landmarks)
        stats.add(res)
        size = int(min(x2 - x1, y2 - y1))
        print(
            f"{tag:<28} mặt {size:>4}px | màu da {_fmt_opt(res.face_chroma, 1):>5} | cảnh {_fmt_opt(res.scene_chroma, 1):>5} "
            f"| thật {_fmt_opt(res.model_live_score, 3):>5} | {res.verdict:<7} {res.reason} ({res.elapsed_ms:.1f}ms)"
        )
        if annotated is not None:
            color = _COLORS.get(res.verdict, (0, 200, 255))
            p1, p2 = (int(x1), int(y1)), (int(x2), int(y2))
            cv2.rectangle(annotated, p1, p2, color, 2)
            cv2.putText(annotated, f"{res.verdict} {res.reason}", (p1[0], max(12, p1[1] - 6)),
                        cv2.FONT_HERSHEY_SIMPLEX, 0.5, color, 1, cv2.LINE_AA)
    if annotated is not None:
        os.makedirs(save_dir, exist_ok=True)
        safe = "".join(c if c.isalnum() or c in "-_." else "_" for c in tag)
        cv2.imwrite(os.path.join(save_dir, f"{safe}.jpg"), annotated)


def run_capture(cap, label: str, every: int, seconds: Optional[float], detector, checker, save_dir) -> Stats:
    stats = Stats(label)
    idx = 0
    t_end = time.time() + seconds if seconds else None
    while True:
        ok, frame = cap.read()
        if not ok or frame is None:
            break
        if t_end is not None and time.time() > t_end:
            break
        if idx % every == 0:
            process_frame(frame, detector, checker, stats, f"{label}#{idx}", save_dir)
        idx += 1
    cap.release()
    return stats


def main() -> int:
    # Console Windows (cp1252) không in được tiếng Việt khi chuyển hướng output
    for stream in (sys.stdout, sys.stderr):
        if hasattr(stream, "reconfigure"):
            stream.reconfigure(encoding="utf-8", errors="replace")
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("inputs", nargs="*", help="File ảnh hoặc video")
    parser.add_argument("--source", help="Nguồn trực tiếp: URL RTSP hoặc số thứ tự webcam (vd 0)")
    parser.add_argument("--seconds", type=float, default=30.0, help="Thời gian đọc nguồn trực tiếp (giây)")
    parser.add_argument("--label", default=None, help="Tên hiển thị cho nguồn trực tiếp")
    parser.add_argument("--every", type=int, default=5, help="Video: chấm 1 frame mỗi N frame")
    parser.add_argument("--save-dir", default=None, help="Lưu frame có vẽ kết luận vào thư mục này")
    parser.add_argument("--cpu", action="store_true", help="Chạy ONNX trên CPU")
    args = parser.parse_args()
    if not args.inputs and not args.source:
        parser.error("cần ít nhất 1 file hoặc --source")

    prefer_gpu = False if args.cpu else None
    detector = FaceDetector(use_cuda=not args.cpu)
    checker = FaceLivenessChecker(prefer_gpu=prefer_gpu)
    print(f"MiniFASNet: {'đã nạp' if checker.model_ready else 'KHÔNG có model -> chỉ lớp màu'} | "
          f"ngưỡng: da xám < {checker.face_max_chroma}, cảnh màu >= {checker.scene_min_chroma}, "
          f"thật >= {checker.model_threshold}, mặt >= {checker.model_min_face_px}px (model) / "
          f"{checker.color_min_face_px}px (màu)\n")

    all_stats: List[Stats] = []
    every = max(1, args.every)
    for path in args.inputs:
        label = os.path.basename(path)
        if os.path.splitext(path)[1].lower() in IMAGE_EXTS:
            frame = cv2.imdecode(np.fromfile(path, dtype=np.uint8), cv2.IMREAD_COLOR)
            if frame is None:
                print(f"Không đọc được ảnh {path}")
                continue
            stats = Stats(label)
            process_frame(frame, detector, checker, stats, label, args.save_dir)
            all_stats.append(stats)
        else:
            cap = cv2.VideoCapture(path)
            if not cap.isOpened():
                print(f"Không mở được video {path}")
                continue
            all_stats.append(run_capture(cap, label, every, None, detector, checker, args.save_dir))

    if args.source:
        src = int(args.source) if args.source.isdigit() else args.source
        cap = cv2.VideoCapture(src)
        if not cap.isOpened():
            print(f"Không mở được nguồn {args.source}")
        else:
            all_stats.append(run_capture(cap, args.label or "live", 1, args.seconds, detector, checker, args.save_dir))

    for stats in all_stats:
        stats.print_summary()
    return 0


if __name__ == "__main__":
    sys.exit(main())
