#!/usr/bin/env bash
# 모노드피 전용 리눅스 서버 설치 스크립트 (Ubuntu 22.04/24.04)
#
# 사용법:
#   git clone https://github.com/claudecodeaillm-ux/Agent.git
#   cd Agent/server
#   sudo bash setup.sh
#
# 토큰을 직접 정하고 싶으면:
#   sudo MONO_TOKEN=원하는토큰 bash setup.sh
set -euo pipefail

APP_DIR=/opt/mono-depiy-server
ENV_FILE=/etc/mono-depiy.env
SERVICE=mono-depiy
PORT="${PORT:-8787}"
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

if [ "$(id -u)" -ne 0 ]; then
  echo "관리자 권한이 필요해요. sudo bash setup.sh 로 실행해 주세요." >&2
  exit 1
fi

echo "==> 패키지 목록 갱신"
export DEBIAN_FRONTEND=noninteractive
apt-get update -y
apt-get install -y ca-certificates curl git openssl

# Node.js 20 설치 (이미 18 이상이면 건너뜀)
NODE_MAJOR=0
if command -v node >/dev/null 2>&1; then
  NODE_MAJOR="$(node -p 'process.versions.node.split(".")[0]' 2>/dev/null || echo 0)"
fi
if [ "$NODE_MAJOR" -lt 18 ]; then
  echo "==> Node.js 20 설치"
  curl -fsSL https://deb.nodesource.com/setup_20.x | bash -
  apt-get install -y nodejs
else
  echo "==> Node.js $(node --version) 이미 설치됨"
fi

echo "==> 전용 사용자/폴더 준비"
if ! id mono >/dev/null 2>&1; then
  useradd --system --home-dir "$APP_DIR" --shell /usr/sbin/nologin mono
fi
mkdir -p "$APP_DIR" /opt/ms-playwright
cp "$SCRIPT_DIR/index.js" "$SCRIPT_DIR/package.json" "$APP_DIR/"

echo "==> 의존성 + Playwright Chromium 설치 (몇 분 걸릴 수 있어요)"
cd "$APP_DIR"
npm install --omit=dev --no-audit --no-fund
export PLAYWRIGHT_BROWSERS_PATH=/opt/ms-playwright
npx playwright install --with-deps chromium
chown -R mono:mono "$APP_DIR" /opt/ms-playwright

echo "==> 토큰 설정"
if [ -n "${MONO_TOKEN:-}" ]; then
  TOKEN="$MONO_TOKEN"
elif [ -f "$ENV_FILE" ] && grep -q '^MONO_TOKEN=' "$ENV_FILE"; then
  TOKEN="$(grep '^MONO_TOKEN=' "$ENV_FILE" | cut -d= -f2-)"
  echo "기존 토큰을 그대로 써요."
else
  TOKEN="$(openssl rand -hex 32)"
fi
cat > "$ENV_FILE" <<EOF
MONO_TOKEN=$TOKEN
PORT=$PORT
HOST=0.0.0.0
PLAYWRIGHT_BROWSERS_PATH=/opt/ms-playwright
EOF
chmod 600 "$ENV_FILE"

echo "==> systemd 서비스 등록"
cat > "/etc/systemd/system/$SERVICE.service" <<EOF
[Unit]
Description=Mono Depiy Linux Server
After=network-online.target
Wants=network-online.target

[Service]
Type=simple
User=mono
WorkingDirectory=$APP_DIR
EnvironmentFile=$ENV_FILE
Environment=HOME=$APP_DIR
ExecStart=/usr/bin/node $APP_DIR/index.js
Restart=always
RestartSec=3
NoNewPrivileges=true
PrivateTmp=true

[Install]
WantedBy=multi-user.target
EOF

systemctl daemon-reload
systemctl enable "$SERVICE"
systemctl restart "$SERVICE"

# ufw가 켜져 있으면 포트 열기
if command -v ufw >/dev/null 2>&1 && ufw status | grep -qi '^Status: active'; then
  ufw allow "$PORT/tcp" || true
fi

# Oracle Ubuntu 이미지는 iptables가 기본으로 막고 있어, ufw만으로는
# 밖에서 접속이 안 된다. INPUT에 ACCEPT 규칙을 넣고 재부팅 후에도 남긴다.
if command -v iptables >/dev/null 2>&1; then
  if ! iptables -C INPUT -p tcp --dport "$PORT" -j ACCEPT 2>/dev/null; then
    iptables -I INPUT -p tcp --dport "$PORT" -j ACCEPT || true
  fi
  if ! command -v netfilter-persistent >/dev/null 2>&1; then
    apt-get install -y iptables-persistent || true
  fi
  if command -v netfilter-persistent >/dev/null 2>&1; then
    netfilter-persistent save || true
  fi
fi

echo "==> 상태 확인"
sleep 2
if curl -fsS "http://127.0.0.1:$PORT/health"; then
  echo
  echo "설치 완료!"
else
  echo "서버가 아직 안 떴어요. 로그 확인: sudo journalctl -u $SERVICE -n 50" >&2
fi

PUBLIC_IP="$(curl -fsS --max-time 5 https://api.ipify.org || echo '서버공인IP')"
echo
echo "=================================================="
echo " 서버 주소: http://$PUBLIC_IP:$PORT"
echo " 토큰:     $TOKEN"
echo "=================================================="
echo "앱 연결 설정에 위 주소와 토큰을 넣어 주세요."
echo "토큰은 비밀번호와 같아요. 다른 사람에게 공유하지 마세요."
echo "Oracle Cloud라면 콘솔에서 TCP $PORT 포트도 열어야 해요 (README 참고)."
