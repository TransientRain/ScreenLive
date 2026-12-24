#!/usr/bin/env bash
# 不依赖 Docker，直接安装 MediaMTX 二进制并注册 systemd 服务
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
INSTALL_DIR="${INSTALL_DIR:-/opt/mediamtx}"
SERVICE_NAME="${SERVICE_NAME:-mediamtx}"
GH_PROXY="${GH_PROXY:-}"

if [ "$(id -u)" -ne 0 ]; then
  echo "请用 root 运行：sudo $0"
  exit 1
fi

ARCH_RAW="$(uname -m)"
case "$ARCH_RAW" in
  x86_64|amd64)   ARCH="amd64" ;;
  aarch64|arm64)  ARCH="arm64" ;;
  armv7l|armv7)   ARCH="armv7" ;;
  armv6l|armv6)   ARCH="armv6" ;;
  i386|i686)      ARCH="386"   ;;
  *) echo "不支持的架构: $ARCH_RAW"; exit 1 ;;
esac

# 取最新 tag，失败则用内置版本
VERSION="${MEDIAMTX_VERSION:-}"
if [ -z "$VERSION" ]; then
  VERSION="$(curl -sI --max-time 15 https://github.com/bluenviron/mediamtx/releases/latest \
    | tr -d '\r' | awk -F'/tag/' 'tolower($1) ~ /^location:/ {print $2}' | head -n1 || true)"
fi
if [ -z "${VERSION:-}" ]; then
  VERSION="v1.9.3"
fi

FILE="mediamtx_${VERSION}_linux_${ARCH}.tar.gz"
BASE="https://github.com/bluenviron/mediamtx/releases/download/${VERSION}/${FILE}"

echo "架构: ${ARCH}   版本: ${VERSION}"
echo "安装目录: ${INSTALL_DIR}"

mkdir -p "$INSTALL_DIR"
cd "$INSTALL_DIR"

try_download() {
  echo "GET $1"
  curl -fL --retry 2 --connect-timeout 15 --max-time 300 -o "$FILE" "$1"
}

if ! try_download "$BASE"; then
  echo "直连 GitHub 失败，尝试镜像前缀…"
  for p in ${GH_PROXY} "https://ghfast.top/" "https://gh-proxy.com/" "https://mirror.ghproxy.com/"; do
    [ -z "$p" ] && continue
    if try_download "${p}${BASE}"; then
      break
    fi
  done
fi

if [ ! -s "$FILE" ]; then
  echo "下载失败。可手动下载: ${BASE}"
  echo "放到 ${INSTALL_DIR}/${FILE} 后重跑本脚本。"
  exit 1
fi

tar xzf "$FILE"
chmod +x "${INSTALL_DIR}/mediamtx"
cp "${SCRIPT_DIR}/mediamtx.yml" "${INSTALL_DIR}/mediamtx.yml"

cat > "/etc/systemd/system/${SERVICE_NAME}.service" <<EOF
[Unit]
Description=MediaMTX RTMP/WebRTC server
After=network-online.target
Wants=network-online.target

[Service]
ExecStart=${INSTALL_DIR}/mediamtx ${INSTALL_DIR}/mediamtx.yml
WorkingDirectory=${INSTALL_DIR}
Restart=always
RestartSec=2
LimitNOFILE=65536

[Install]
WantedBy=multi-user.target
EOF

systemctl daemon-reload
systemctl enable --now "$SERVICE_NAME"
sleep 1
systemctl --no-pager --full status "$SERVICE_NAME" | head -n 20 || true

echo
echo "监听端口："
ss -lntup | grep -E ':(1935|8889|8189|8888)\b' || true

SERVER_IP="${SERVER_IP:-YOUR_SERVER_IP}"
echo
echo "推流地址: rtmp://${SERVER_IP}:1935/live/screen"
echo "播放地址: http://${SERVER_IP}:8889/live/screen"
echo "WHEP 端点: http://${SERVER_IP}:8889/live/screen/whep"
echo
echo "日志: journalctl -u ${SERVICE_NAME} -f"
echo "停止: systemctl stop ${SERVICE_NAME}"
echo "放行端口: 1935/tcp  8889/tcp  8189/udp  8888/tcp"
