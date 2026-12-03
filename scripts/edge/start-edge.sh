#!/usr/bin/env bash
# Khoi dong edge (camera + MediaMTX + ai-service) noi voi cloud (Railway), dung cho demo.
# Cach dung:  bash ~/dev/SEP/scripts/edge/start-edge.sh [CAM-005]
# Khong chua bi mat: doc bien tu ~/dev/SEP_secrets/edge.env.sh

CAMERA_CODE="${1:-CAM-005}"
CAMERA_IP="${CAMERA_IP:-192.168.2.2}"
REPO="$HOME/dev/SEP"
SECRETS="$HOME/dev/SEP_secrets"
ENV_FILE="$SECRETS/edge.env.sh"
CA_OVERRIDE="$REPO/docker-compose.edge.yml"
STATUS_DIR="$HOME/dev/SEP_status"
PID_FILE="$STATUS_DIR/edge-ai-service.pid"
WEB_URL="https://ai-based-intelligent-campus-securit.vercel.app"
PATH_NAME="$(echo "$CAMERA_CODE" | tr '[:upper:]' '[:lower:]')"

ok()   { printf "  \033[32mOK\033[0m   %s\n" "$1"; }
warn() { printf "  \033[33mCHU Y\033[0m %s\n" "$1"; }
fail() { printf "  \033[31mLOI\033[0m  %s\n" "$1"; exit 1; }
step() { printf "\n\033[1m[%s] %s\033[0m\n" "$1" "$2"; }

mkdir -p "$STATUS_DIR"

step 1 "Docker"
if ! docker info >/dev/null 2>&1; then
  open -a Docker
  for i in $(seq 1 60); do docker info >/dev/null 2>&1 && break; sleep 2; done
fi
docker info >/dev/null 2>&1 && ok "Docker dang chay" || fail "Docker chua chay duoc, mo Docker Desktop roi chay lai"
docker stop sep_ai_service >/dev/null 2>&1 && warn "Da dung container sep_ai_service cu (chiem cong 8000)"

step 2 "Camera"
ifconfig bridge100 2>/dev/null | grep -q "inet 192.168.2.1" \
  && ok "Internet Sharing dang bat (bridge100 = 192.168.2.1)" \
  || fail "Chua bat Internet Sharing toi AX88179B (System Settings > General > Sharing)"
ping -c 2 -t 3 "$CAMERA_IP" >/dev/null 2>&1 \
  && ok "Ping camera $CAMERA_IP thong" \
  || fail "Khong ping duoc camera $CAMERA_IP (kiem day mang, nguon camera, cat /var/db/dhcpd_leases)"
nc -z -w 3 "$CAMERA_IP" 554 >/dev/null 2>&1 && ok "Cong RTSP 554 mo" || fail "Camera khong mo cong RTSP 554"

step 3 "Bien moi truong edge"
[ -f "$ENV_FILE" ] || fail "Khong thay $ENV_FILE"
# shellcheck disable=SC1090
source "$ENV_FILE"
missing=""
for v in MQTT_BROKER_HOST MQTT_BROKER_PORT MQTT_AI_PASSWORD MQTT_AI_CLIENT_ID BACKEND_API_URL INTERNAL_SERVICE_KEY \
         MINIO_ENDPOINT MINIO_ROOT_USER MINIO_ROOT_PASSWORD POSTGRES_PASSWORD MEDIAMTX_AUTH_HTTP_ADDRESS; do
  [ -n "${!v:-}" ] || missing="$missing $v"
done
[ -z "$missing" ] && ok "Du bien (khong in gia tri)" || fail "Thieu bien:$missing"

step 4 "Mang toi cloud"
code=$(curl -s -o /dev/null -w "%{http_code}" --max-time 10 "$BACKEND_API_URL/actuator/health")
[ "$code" = "200" ] && ok "Backend Railway tra 200" || fail "Backend Railway tra '$code' (Railway dung / het credit?)"
host="${BACKEND_API_URL#https://}"; host="${host%%/*}"
issuer=$(echo | openssl s_client -connect "$host:443" -servername "$host" 2>/dev/null | openssl x509 -noout -issuer 2>/dev/null)
if echo "$issuer" | grep -qi "fsoft\|fortinet\|captive"; then
  fail "Mang hien tai chen chung chi (TLS inspection: $issuer). Chuyen sang hotspot 4G"
fi
ok "Khong thay TLS inspection"

step 5 "MediaMTX (kem chung chi goc de goi HTTPS Railway)"
[ -f "$CA_OVERRIDE" ] || fail "Khong thay $CA_OVERRIDE (pull lai repo)"
cd "$REPO" || fail "Khong vao duoc $REPO"
docker compose -f docker-compose.yml -f "$CA_OVERRIDE" up -d --force-recreate mediamtx >/dev/null 2>&1 \
  || fail "Khong tao duoc MediaMTX (xem: docker compose logs mediamtx)"
docker inspect sep_mediamtx --format '{{range .Config.Env}}{{println .}}{{end}}' | grep -q "MTX_AUTHHTTPADDRESS=https://" \
  && ok "MediaMTX hoi backend Railway" || fail "MediaMTX khong tro ve backend Railway"
docker inspect sep_mediamtx --format '{{range .Mounts}}{{println .Destination}}{{end}}' | grep -q "ca-certificates.crt" \
  && ok "Da mount chung chi goc" || fail "Chua mount chung chi goc"

step 6 "ai-service"
old=$(pgrep -f "uvicorn src.main:app" || true)
if [ -n "$old" ]; then kill $old; sleep 3; warn "Da dung ai-service cu (PID $old)"; fi
if lsof -nP -iTCP:8000 -sTCP:LISTEN >/dev/null 2>&1; then
  fail "Cong 8000 van bi chiem: $(lsof -nP -iTCP:8000 -sTCP:LISTEN | tail -1)"
fi
LOG="$STATUS_DIR/ai-service-$(date +%Y%m%d-%H%M).log"
cd "$REPO/ai-service" || fail "Khong vao duoc ai-service"
# shellcheck disable=SC1091
source .venv/bin/activate || fail "Khong co ai-service/.venv"
PYTHONUNBUFFERED=1 nohup python -m uvicorn src.main:app --host 0.0.0.0 --port 8000 > "$LOG" 2>&1 &
AI_PID=$!
echo "$AI_PID" > "$PID_FILE"
caffeinate -dims -w "$AI_PID" >/dev/null 2>&1 &
for i in $(seq 1 90); do
  curl -s -o /dev/null --max-time 2 http://localhost:8000/health && break
  kill -0 "$AI_PID" 2>/dev/null || fail "ai-service tat ngay khi khoi dong, xem $LOG"
  sleep 2
done
curl -s -o /dev/null --max-time 2 http://localhost:8000/health && ok "ai-service chay (PID $AI_PID), log: $LOG" \
  || fail "ai-service chua len sau 3 phut, xem $LOG"
grep -q "Kết nối thành công tới MQTT" "$LOG" && ok "Noi MQTT cloud" || warn "Chua thay dong noi MQTT thanh cong trong log"

step 7 "Luong $CAMERA_CODE (path $PATH_NAME)"
for i in $(seq 1 30); do
  docker logs --since 5m sep_mediamtx 2>&1 | grep -q "\[path $PATH_NAME\] stream is available and online" && break
  sleep 2
done
if docker logs --since 5m sep_mediamtx 2>&1 | grep -q "\[path $PATH_NAME\] stream is available and online"; then
  ok "MediaMTX dang nhan video $CAMERA_CODE"
else
  warn "Chua co luong $PATH_NAME sau 60 giay. Tren web: tat roi bat lai stream $CAMERA_CODE, sau do chay:"
  echo "       docker logs --since 2m sep_mediamtx 2>&1 | grep -i $PATH_NAME | tail"
fi

step 8 "Mo web"
open -a "Google Chrome" "$WEB_URL" 2>/dev/null && ok "Da mo Chrome: $WEB_URL" || warn "Mo bang tay: $WEB_URL (Chrome, khong dung Safari)"
printf "\nXem log ai-service:  tail -f %s\nDung edge:           bash %s/scripts/edge/stop-edge.sh\n" "$LOG" "$REPO"
