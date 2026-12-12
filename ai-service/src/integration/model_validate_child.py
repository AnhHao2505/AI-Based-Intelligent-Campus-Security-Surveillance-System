"""
G4 P2: kiểm một file model ONNX trong TIẾN TRÌNH CON (không chạy trong tiến trình ai-service).

Chạy: python model_validate_child.py <đường_dẫn.onnx>
In đúng MỘT dòng JSON ra stdout (dòng cuối):
  thành công: {"ok": true, "class_names": [...], "imgsz": [h, w], "task": "detect", "ultralytics_version": "...", "infer_ms": 12.3}
  thất bại:   {"ok": false, "error": "<lý do>"}

File này cố tình KHÔNG import src.* (src.config đọc .env và đòi INTERNAL_SERVICE_KEY): tiến trình con chạy với biến môi
trường tối thiểu, không có secret. Chỉ nhận đuôi .onnx: không bao giờ nạp .pt (pickle) ở đây.
"""
import json
import os
import sys
import time


def _emit(obj) -> None:
    sys.stdout.write("\n" + json.dumps(obj, ensure_ascii=False) + "\n")
    sys.stdout.flush()


def _imgsz_of(model) -> list:
    """imgsz từ metadata ultralytics; không có thì đọc shape input của graph (spike Q4)."""
    try:
        backend = getattr(getattr(model, "predictor", None), "model", None)
        imgsz = getattr(backend, "imgsz", None)
        if imgsz:
            return [int(x) for x in (imgsz if isinstance(imgsz, (list, tuple)) else (imgsz, imgsz))]
    except Exception:
        pass
    return [640, 640]


def main(argv) -> int:
    if len(argv) != 2:
        _emit({"ok": False, "error": "Thiếu đường dẫn file model"})
        return 2
    path = argv[1]
    if not path.lower().endswith(".onnx"):
        _emit({"ok": False, "error": "Chỉ kiểm file .onnx"})
        return 2
    if not os.path.isfile(path):
        _emit({"ok": False, "error": "Không tìm thấy file model"})
        return 2
    try:
        import numpy as np
        import ultralytics
        from ultralytics import YOLO

        model = YOLO(path, task="detect")
        dummy = np.zeros((640, 640, 3), dtype=np.uint8)
        # Lần đầu tạo session ONNX Runtime (nạp lười), lần sau mới đo thời gian suy luận
        model.predict(source=dummy, device="cpu", verbose=False)
        t0 = time.perf_counter()
        results = model.predict(source=dummy, device="cpu", verbose=False)
        infer_ms = round((time.perf_counter() - t0) * 1000.0, 2)

        names = getattr(model, "names", None) or {}
        if isinstance(names, dict):
            class_names = [str(names[k]) for k in sorted(names)]
        else:
            class_names = [str(n) for n in names]
        if results is None or len(results) == 0:
            raise RuntimeError("Model không trả kết quả cho khung thử")
        _emit({
            "ok": True,
            "class_names": class_names,
            # Model thiếu lớp person không thay được detector người (edge sẽ từ chối khi đổi model)
            "has_person_class": any(n.strip().lower() == "person" for n in class_names),
            "imgsz": _imgsz_of(model),
            "task": str(getattr(model, "task", None) or "detect"),
            "ultralytics_version": getattr(ultralytics, "__version__", None),
            "infer_ms": infer_ms,
        })
        return 0
    except Exception as err:
        _emit({"ok": False, "error": f"{type(err).__name__}: {err}"[:1000]})
        return 1


if __name__ == "__main__":
    sys.exit(main(sys.argv))
