# 服务器部署与运维

以下用 `<SERVER_IP>` 代表服务器的公网 IP 或域名，部署时替换为你的实际地址。

## 1. 环境要求

- Linux（amd64 / arm64），systemd，bash，curl。
- 公网 IP 或已解析域名。
- 放行端口：

| 端口 | 协议 | 用途 | 是否必需 |
|---|---|---|---|
| 1935 | TCP | App RTMP 推流 | 必需 |
| 8889 | TCP | WHEP 信令 + 内置观看页 | 必需 |
| 8189 | UDP | WebRTC 媒体（ICE/DTLS/SRTP） | 必需 |
| 8888 | TCP | HLS 低延迟流（备用，延迟更高） | 可选 |

云安全组与系统防火墙（firewalld / ufw）都要放行。示例：

```bash
# firewalld
sudo firewall-cmd --permanent --add-port=1935/tcp \
  --add-port=8889/tcp --add-port=8189/udp --add-port=8888/tcp
sudo firewall-cmd --reload

# ufw
sudo ufw allow 1935/tcp
sudo ufw allow 8889/tcp
sudo ufw allow 8189/udp
sudo ufw allow 8888/tcp
```

## 2. 安装 MediaMTX

```bash
scp -r screen-live/server root@<SERVER_IP>:/opt/screen-live-server
ssh root@<SERVER_IP>
cd /opt/screen-live-server
chmod +x install-binary.sh apply-config.sh
sudo ./install-binary.sh
```

`install-binary.sh` 会：

1. 检测 CPU 架构；
2. 从 GitHub Releases 下载最新 MediaMTX（失败自动尝试镜像；可用 `MEDIAMTX_VERSION=v1.22.1` 指定版本）；
3. 解压到 `/opt/mediamtx`，复制 `mediamtx.yml`；
4. 写入 `/etc/systemd/system/mediamtx.service` 并 `enable --now`；
5. 注册开机自启。

如已安装过 MediaMTX，仅需修改配置后执行：

```bash
sudo ./apply-config.sh     # 复制 mediamtx.yml 到 /opt/mediamtx 并 systemctl restart mediamtx
```

## 3. `mediamtx.yml` 关键项说明

| 配置 | 值 | 说明 |
|---|---|---|
| `readTimeout` / `writeTimeout` | `600s` | 必须大于 0；静止画面期间 RTMP 可能长时间无数据，默认 10s 会把推流踢掉，网页表现为“stream not found / 重连” |
| `rtmpAddress` | `:1935` | RTMP 推流入口 |
| `webrtcAddress` | `:8889` | WHEP 信令 + MediaMTX 内置观看页 |
| `webrtcLocalUDPAddress` | `:8189` | WebRTC 媒体 UDP 端口（单端口多路复用） |
| `webrtcAllowOrigins` | `["*"]` | 允许任意页面跨域调用 WHEP |
| `webrtcICEServers2` | `[]` | 不使用外部 STUN/TURN |
| `webrtcIPsFromInterfaces` | `yes` | 枚举本机网卡地址作为 ICE 候选；**普通公网云主机保持 yes** |
| `webrtcAdditionalHosts` | `[]` | 额外下发的 ICE 候选；**NAT 云主机（网卡只有 10.x 等内网地址）**改为 `webrtcIPsFromInterfaces: no` 并填入 `["<SERVER_IP>"]`，否则浏览器一直转圈/黑屏 |
| `hls` | `yes`，`hlsVariant: lowLatency` | 可选备用；延迟高于 WHEP，不建议作为默认观看方式 |
| `paths.all_others` | 默认全部路径 | 允许任意随机密钥路径发布/读取 |

NAT 云主机改法示例：

```yaml
webrtcIPsFromInterfaces: no
webrtcAdditionalHosts: ["<SERVER_IP>"]
```

改完执行 `sudo ./apply-config.sh`。

## 4. 验证

```bash
systemctl status mediamtx --no-pager
ss -lntup | grep -E ':(1935|8889|8189|8888)\b'
journalctl -u mediamtx -n 40 --no-pager
```

- 从公网能访问 `http://<SERVER_IP>:8889/` 应返回 MediaMTX 内置页面。
- App 推流后，`journalctl -u mediamtx -f` 应出现 RTMP 连接及 publish 日志；浏览器打开 `http://<SERVER_IP>:8889/live/<KEY>` 出画面。

## 5. 端到端延迟测试

1. 手机安装 App 并配置服务器地址，开始推流（选一个带秒表/毫秒时钟的画面）。
2. 电脑打开 `server/web/latency-test.html?stream=http://<SERVER_IP>:8889/live/<KEY>`（`?stream=` 需 URL 编码）。若没有该测试页，直接把手机与电脑时间对照（手机显示毫秒时钟）也可。
3. 手机端也可以打开同一页加 `?cam=1` 作为被摄目标（可选）。
4. 页面顶部显示本机时间，画面内是手机时间，两者差值即端到端延迟。正常同城/良好网络应小于 1 秒。

## 6. 多观众容量

- MediaMTX 不转码，每个观众只增加服务器出带宽与一条 WebRTC 会话。按 App 默认「标准」预设 2 Mbps 估算：

| 同时观看人数 | 服务器出带宽（约） |
|---|---|
| 10 | 20 Mbps |
| 25 | 50 Mbps |
| 50 | 100 Mbps |

- 自建服务器上 10~50 人主要受公网带宽限制，CPU 占用很低（无转码）。
- 观众所在网络封 UDP 时 WebRTC 可能连不上；MediaMTX 当前配置未启用 TCP ICE 回退，可改用 `:8888` 的 HLS 低延迟流（延迟更高）。

## 7. 升级与日志

```bash
# 查看实时日志
journalctl -u mediamtx -f

# 更新配置
cd /opt/screen-live-server && sudo ./apply-config.sh

# 重启 / 停止
sudo systemctl restart mediamtx
sudo systemctl stop mediamtx
```

## 8. 故障排查

| 现象 | 排查方向 |
|---|---|
| App 提示连接推流服务器失败 | 服务器地址是否只填了 IP/域名；`1935/tcp` 是否放行；`systemctl status mediamtx` 是否运行；安全组 |
| 浏览器打开观看页显示 stream not found | App 尚未开始推流或已停止；密钥与 App 内不一致；`readTimeout` 是否生效（应为 600s） |
| WHEP 返回 201 但一直转圈/黑屏 | ICE 候选问题：NAT 云主机按上表设置 `webrtcAdditionalHosts`；放行 `8189/udp` |
| 画面卡顿、延迟逐渐增大 | 手机上行不足，降低码率/分辨率；检查服务器出带宽是否跑满；确认观看端不是 HLS |
| 画面每约 10 秒断开一次 | `readTimeout` 被改成了默认值或小值，恢复 `600s` |
| 服务器迁移/换域名 | 更新 `mediamtx.yml` 的 `webrtcAdditionalHosts` 并重启；App 内更新服务器地址保存 |
