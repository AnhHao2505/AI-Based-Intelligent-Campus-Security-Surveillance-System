#!/usr/bin/env bash
# Build image sandbox chuyển .pt -> .onnx (G4 P2). Chạy trên máy edge có Docker.
#   ai-service/sandbox/build.sh                       -> icss-model-convert:latest
#   IMAGE=icss-model-convert:v2 ai-service/sandbox/build.sh
# Phiên bản ultralytics / torch nên khớp môi trường ai-service đang chạy (pip show ultralytics torch).
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
IMAGE="${IMAGE:-icss-model-convert:latest}"
ULTRALYTICS_VERSION="${ULTRALYTICS_VERSION:-8.4.219}"
TORCH_VERSION="${TORCH_VERSION:-2.15.0}"

if ! command -v docker >/dev/null 2>&1; then
  echo "Không tìm thấy docker. Cài Docker trước khi build sandbox." >&2
  exit 1
fi

docker build \
  -f "${SCRIPT_DIR}/Dockerfile.convert" \
  --build-arg "ULTRALYTICS_VERSION=${ULTRALYTICS_VERSION}" \
  --build-arg "TORCH_VERSION=${TORCH_VERSION}" \
  -t "${IMAGE}" \
  "${SCRIPT_DIR}"

docker image ls "${IMAGE}"
