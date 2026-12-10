# Sandbox chuyển model `.pt` sang `.onnx` (G4 P2)

File `.pt` người dùng tải lên là pickle: nạp nó là chạy mã tuỳ ý. ai-service **không bao giờ** nạp `.pt` tải lên bằng
`YOLO()` trong tiến trình của mình. RPC `CONVERT_MODEL` tải `.pt` về thư mục tạm rồi chuyển trong container này.

## Yêu cầu

- Docker trên máy edge (lệnh `docker` có trong `PATH` của tiến trình ai-service). Không có Docker thì RPC trả
  `ERR_MODEL_CONVERT_NO_DOCKER` ("Edge không có Docker để chuyển .pt").
- Build image một lần, có mạng (lúc chạy container không có mạng).

## Build

```bash
cd ai-service/sandbox
./build.sh
```

Biến tuỳ chọn: `IMAGE` (mặc định `icss-model-convert:latest`, khớp `MODEL_CONVERT_IMAGE` của ai-service),
`ULTRALYTICS_VERSION`, `TORCH_VERSION` (nên khớp `pip show ultralytics torch` của ai-service).

## Cách ai-service chạy container

```
docker run --rm --name icss-convert-<id> --pull never --network none --cpus 2 --memory 4g --pids-limit 256 \
  --read-only --tmpfs /tmp:rw,size=1g --cap-drop ALL --security-opt no-new-privileges --user <uid>:<gid> \
  -v <pt_dir>:/in:ro -v <out_dir>:/out icss-model-convert:latest --imgsz 640
```

Không mount `.env`, không truyền biến môi trường. Quá `timeout_s` (mặc định `MODEL_CONVERT_TIMEOUT_SECONDS` = 600) thì
`docker kill`. Kết quả: `/out/model.onnx` + `/out/metadata.json`.
