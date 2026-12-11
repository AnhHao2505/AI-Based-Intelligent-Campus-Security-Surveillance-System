"""
Tạo 2 model ONNX MiniFASNet cho lớp B chống giả mạo bằng ảnh in (src/core/face_liveness.py).

  1. Tải trọng số .pth gốc của Silent-Face-Anti-Spoofing (Minivision, Apache-2.0) và kiểm tra SHA-256.
  2. Dựng mạng bằng tools/third_party/minifasnet/MiniFASNet.py (bản sao nguyên gốc, đọc được trong repo),
     nạp trọng số bằng torch.load(weights_only=True) (không chạy code trong file .pth).
  3. Xuất ONNX input 1x3x80x80 (ảnh BGR 0-255, chiều batch động), output logits 3 lớp; so kết quả ONNX với PyTorch.

Cần torch (CPU là đủ), chỉ dùng lúc xuất; AI Service chạy model bằng onnxruntime. torch mới (exporter dynamo) cần
thêm: pip install onnxscript.

Chạy từ thư mục ai-service:
  python tools/export_minifasnet_onnx.py              # ghi vào models/
  python tools/export_minifasnet_onnx.py --out-dir models --force
"""
import argparse
import hashlib
import importlib.util
import os
import sys
import tempfile
import urllib.request

AI_SERVICE_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
ARCH_FILE = os.path.join(AI_SERVICE_DIR, "tools", "third_party", "minifasnet", "MiniFASNet.py")
BASE_URL = "https://raw.githubusercontent.com/minivision-ai/Silent-Face-Anti-Spoofing/master/resources/anti_spoof_models"

# (file .pth, sha256, tên hàm dựng mạng, file ONNX ra) - tên ONNX khớp MODEL_LIVENESS_*_PATH trong src/config.py
MODELS = [
    ("2.7_80x80_MiniFASNetV2.pth",
     "a5eb02e1843f19b5386b953cc4c9f011c3f985d0ee2bb9819eea9a142099bec0",
     "MiniFASNetV2", "minifasnet_v2_2.7_80x80.onnx"),
    ("4_0_0_80x80_MiniFASNetV1SE.pth",
     "84ee1d37d96894d5e82de5a57df044ef80a58be2b218b5ed7cdfd875ec2f5990",
     "MiniFASNetV1SE", "minifasnet_v1se_4.0_80x80.onnx"),
]
# get_kernel(80, 80) của repo gốc: ((80 + 15) // 16, (80 + 15) // 16)
CONV6_KERNEL = (5, 5)


def _sha256(path: str) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def _download(name: str, expected_sha: str, dest_dir: str) -> str:
    dest = os.path.join(dest_dir, name)
    url = f"{BASE_URL}/{name}"
    print(f"Tải {url}")
    with urllib.request.urlopen(url, timeout=120) as resp, open(dest, "wb") as f:
        f.write(resp.read())
    actual = _sha256(dest)
    if actual != expected_sha:
        raise SystemExit(f"SHA-256 của {name} không khớp (được {actual}, cần {expected_sha}) -> dừng, không xuất model")
    return dest


def _load_arch():
    spec = importlib.util.spec_from_file_location("minifasnet_arch", ARCH_FILE)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def _export(torch, net, sample, out_path: str) -> None:
    kwargs = dict(input_names=["input"], output_names=["logits"], opset_version=17)
    # Chiều batch động: AI Service chấm nhiều khuôn mặt cùng khung hình trong một lần chạy (FaceLivenessChecker.check_many)
    batch_axes = {"input": {0: "batch"}, "logits": {0: "batch"}}
    try:
        torch.onnx.export(net, sample, out_path, dynamo=False, dynamic_axes=batch_axes, **kwargs)
    except TypeError:
        # torch cũ chưa có tham số dynamo
        torch.onnx.export(net, sample, out_path, dynamic_axes=batch_axes, **kwargs)
    except Exception as legacy_err:
        print(f"Exporter cũ lỗi ({legacy_err}), thử exporter dynamo (cần onnxscript)...")
        batch = torch.export.Dim("batch", min=1, max=64)
        torch.onnx.export(net, sample, out_path, dynamo=True, dynamic_shapes=({0: batch},), **kwargs)


def main() -> int:
    # Console Windows (cp1252) không in được tiếng Việt khi chuyển hướng output
    for stream in (sys.stdout, sys.stderr):
        if hasattr(stream, "reconfigure"):
            stream.reconfigure(encoding="utf-8", errors="replace")
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--out-dir", default=os.path.join(AI_SERVICE_DIR, "models"))
    parser.add_argument("--force", action="store_true", help="Ghi đè file ONNX đã có")
    args = parser.parse_args()

    try:
        import numpy as np
        import onnxruntime as ort
        import torch
    except ImportError as e:
        print(f"Thiếu thư viện: {e}. Cài: pip install torch onnxruntime numpy")
        return 1

    arch = _load_arch()
    os.makedirs(args.out_dir, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="minifasnet-") as tmp:
        for pth_name, sha, ctor_name, onnx_name in MODELS:
            out_path = os.path.join(args.out_dir, onnx_name)
            if os.path.exists(out_path) and not args.force:
                print(f"Đã có {out_path} (thêm --force để ghi đè)")
                continue
            pth_path = _download(pth_name, sha, tmp)

            net = getattr(arch, ctor_name)(conv6_kernel=CONV6_KERNEL)
            state = torch.load(pth_path, map_location="cpu", weights_only=True)
            state = {(k[7:] if k.startswith("module.") else k): v for k, v in state.items()}
            net.load_state_dict(state)
            net.eval()

            sample = torch.rand(1, 3, 80, 80) * 255.0
            _export(torch, net, sample, out_path)

            with torch.no_grad():
                ref = net(sample).numpy()
            sess = ort.InferenceSession(out_path, providers=["CPUExecutionProvider"])
            got = sess.run(None, {sess.get_inputs()[0].name: sample.numpy()})[0]
            diff = float(np.abs(ref - got).max())
            if diff > 1e-3:
                raise SystemExit(f"{onnx_name}: ONNX lệch PyTorch {diff:.2e} -> file không dùng được")
            print(f"✅ {out_path} ({os.path.getsize(out_path) / 1024:.0f} KB, lệch PyTorch tối đa {diff:.1e})")
    return 0


if __name__ == "__main__":
    sys.exit(main())
