# G4 ONNX spike (thử nghiệm, không thuộc code chạy thật)

So sánh YOLO `.pt` và `.onnx` (CPU) với đúng tham số của `src/core/human_detector.py`:
`model.track(classes=[0], conf=0.35, tracker=config/bytetrack_surveillance.yaml, device="cpu")` và bộ lọc kích thước / tỷ lệ hộp.

Script không import `src.*` (tránh đọc `.env`). Model và video nằm ngoài repo, không commit.

## Chạy

```
cd ai-service
python3.11 -m venv .venv
.venv/bin/pip install ultralytics opencv-python-headless numpy lapx scipy onnxruntime onnx psutil pyyaml
.venv/bin/python -c "from ultralytics import YOLO; YOLO('yolo26n.pt').export(format='onnx', imgsz=640, dynamic=False)"
.venv/bin/python lab/g4_onnx_spike/bench.py all --pt PATH.pt --onnx PATH.onnx --videos A.MOV B.MOV --out-dir OUT
.venv/bin/python lab/g4_onnx_spike/bench.py q4 --pt PATH.pt --onnx PATH.onnx --out-dir OUT
```

Mặc định đọc `~/dev/SEP_backups/models/` và `~/Downloads/g1-*.MOV`, ghi vào `~/dev/SEP_backups/reports/g4-onnx-spike/`.

## Biến thể đo

| Tên | Mô tả |
|---|---|
| `pt` | `.pt` như production (ultralytics predict mặc định `rect=True`, letterbox 640x384 với khung dọc 1080x1920) |
| `pt_sq` | `.pt` với `rect=False` (letterbox vuông 640x640, cùng đầu vào với ONNX tĩnh) |
| `onnx` | `.onnx` xuất `imgsz=640, dynamic=False` (đầu vào cố định 640x640) |

Mỗi lần đo chạy trong một tiến trình riêng (RAM và thời gian nạp không bị nhiễm); 10 khung đầu không tính vào thống kê.
Video dọc (metadata xoay 90°): OpenCV tự áp xoay, khung đưa vào model là 1080x1920 (rộng x cao) và đã dựng đứng.
