"""
Entrypoint của image icss-model-convert (G4 P2). Chạy TRONG container không mạng.

Đọc đúng một file /in/*.pt, export ONNX tĩnh (dynamic=False, simplify=True, CPU), ghi:
  /out/model.onnx
  /out/metadata.json  {class_names, imgsz, task, ultralytics_version, torch_version, source_file}
Mã thoát khác 0 + thông điệp ra stderr khi lỗi.
"""
import argparse
import glob
import json
import os
import shutil
import sys


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--imgsz", type=int, default=640)
    args = parser.parse_args()

    candidates = sorted(glob.glob("/in/*.pt"))
    if len(candidates) != 1:
        print(f"Cần đúng 1 file .pt trong /in, thấy {len(candidates)}", file=sys.stderr)
        return 2

    # /in chỉ đọc, ultralytics ghi file export cạnh file nguồn -> chép sang /tmp
    work_dir = "/tmp/work"
    os.makedirs(work_dir, exist_ok=True)
    src = os.path.join(work_dir, "model.pt")
    shutil.copyfile(candidates[0], src)

    import torch
    import ultralytics
    from ultralytics import YOLO

    model = YOLO(src)
    task = str(getattr(model, "task", "") or "")
    if task != "detect":
        print(f"Chỉ hỗ trợ model detect, model này là {task!r}", file=sys.stderr)
        return 3
    exported = model.export(format="onnx", imgsz=args.imgsz, dynamic=False, simplify=True, device="cpu")
    if not exported or not os.path.isfile(str(exported)):
        print("Export ONNX không tạo ra file", file=sys.stderr)
        return 4

    shutil.copyfile(str(exported), "/out/model.onnx")
    names = getattr(model, "names", None) or {}
    class_names = [str(names[k]) for k in sorted(names)] if isinstance(names, dict) else [str(n) for n in names]
    metadata = {
        "class_names": class_names,
        "imgsz": [args.imgsz, args.imgsz],
        "task": task,
        "ultralytics_version": getattr(ultralytics, "__version__", None),
        "torch_version": getattr(torch, "__version__", None),
        "source_file": os.path.basename(candidates[0]),
    }
    with open("/out/metadata.json", "w", encoding="utf-8") as fh:
        json.dump(metadata, fh, ensure_ascii=False)
    print(json.dumps({"ok": True, "classes": len(class_names)}))
    return 0


if __name__ == "__main__":
    sys.exit(main())
