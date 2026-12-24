#!/usr/bin/env bash
# 把本目录的 mediamtx.yml 复制到 /opt/mediamtx 并重启 mediamtx（需已用 install-binary.sh 安装）
set -euo pipefail
cd "$(dirname "$0")"

if [ "$(id -u)" -ne 0 ]; then
  echo "请用 root 运行：sudo $0"
  exit 1
fi

if ! systemctl list-unit-files 2>/dev/null | grep -q '^mediamtx\.service'; then
  echo "未检测到 mediamtx.service，请先运行：sudo ./install-binary.sh"
  exit 1
fi

cp mediamtx.yml /opt/mediamtx/mediamtx.yml
systemctl restart mediamtx
sleep 1
systemctl --no-pager --full status mediamtx | head -n 10 || true

echo
echo "已更新 /opt/mediamtx/mediamtx.yml 并重启 mediamtx"
grep -E '^(readTimeout|writeTimeout):' /opt/mediamtx/mediamtx.yml || true
echo "日志: journalctl -u mediamtx -f"
