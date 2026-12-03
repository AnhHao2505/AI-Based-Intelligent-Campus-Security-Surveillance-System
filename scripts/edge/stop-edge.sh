#!/usr/bin/env bash
# Dung ai-service va MediaMTX cua edge. Nho tat stream camera tren web truoc de ngung ghi hinh len MinIO.
PID_FILE="$HOME/dev/SEP_status/edge-ai-service.pid"
pids="$(cat "$PID_FILE" 2>/dev/null) $(pgrep -f 'uvicorn src.main:app' || true)"
for p in $pids; do kill "$p" 2>/dev/null && echo "Da dung ai-service PID $p"; done
rm -f "$PID_FILE"
cd "$HOME/dev/SEP" && docker compose stop mediamtx
lsof -nP -iTCP:8000 -sTCP:LISTEN >/dev/null 2>&1 && echo "CHU Y: cong 8000 van bi chiem" || echo "Cong 8000 da trong"
