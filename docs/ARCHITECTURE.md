# 架构与实现原理

## 1. 总览

ScreenLive 由三段组成，全部走标准协议（RTMP 推流 + WHEP 拉流），手机与服务器之间没有自定义私有协议：

```mermaid
sequenceDiagram
    participant P as Android App
    participant M as MediaMTX
    participant B as 浏览器

    P->>M: TCP 1935 RTMP handshake + connect/createStream/publish
    P->>M: AVC sequence header (SPS/PPS)
    P->>M: FLV AVC NALU（关键帧内嵌 SPS/PPS）
    B->>M: POST /live/<KEY>/whep (SDP Offer)
    M-->>B: 201 Created (SDP Answer)
    M-->>B: WebRTC SRTP (H.264 仅视频)
    Note over P,M: 旋转/换区时同一 RTMP 连接补发新 AVC 序列头
    Note over M,B: MediaMTX 原地更新流格式，WHEP 会话不重连
```

## 2. 手机端管线

### 2.1 采集

- `MainActivity` 申请 `SYSTEM_ALERT_WINDOW`、通知权限（Android 13+）与 `MediaProjection` 录屏授权，把授权结果通过 `Intent` 交给前台服务 `CaptureService`。
- `CaptureService` 启动前台服务（`foregroundServiceType="mediaProjection"`，渠道 `screenlive_stream_v2`，常驻通知 + 计时 + 停止按钮）。
- `MediaProjection.createVirtualDisplay()` 创建与屏幕同尺寸的虚拟显示，输出到 `SurfaceTexture`（OES 外部纹理），不经过 `ImageReader`，避免多帧缓冲积压。
- 悬浮层 `RegionOverlayView` 负责框选：全屏半透明遮罩、拖拽矩形、显示上次区域虚线预览与「沿用上次区域」按钮。

### 2.2 裁剪、缩放与帧率节流（`GlRenderer`）

- EGL 环境 + OES 纹理采样，把框选区域直接绘制到 `MediaCodec` 的输入 Surface。
- 输出尺寸 = 框选区域尺寸（取偶数），再按「输出长边上限」等比缩小；采样时仍从源纹理裁剪区域映射，不先缩放整屏。
- `drawFrame()` 在 `updateTexImage()` 之后按 `1000 / targetFps` 毫秒节流（留约 15% 容差），避免 60Hz 屏幕的每次回调都送入编码器导致 60fps 回灌到 30fps 编码器。
- 输出旋转按选区与屏幕方向的归一化坐标换算，见 2.5。

### 2.3 编码（`H264Encoder`）

- 硬件 H.264（`MediaFormat.MIMETYPE_VIDEO_AVC`），`COLOR_FormatSurface` Surface 输入，异步 `MediaCodec.Callback` 输出。
- 参数：`KEY_BITRATE_MODE = CBR`、`KEY_PROFILE = Baseline`（不支持时回退基础参数）、`KEY_FRAME_RATE`、`KEY_I_FRAME_INTERVAL = 1s`、无 B 帧。
- `KEY_REPEAT_PREVIOUS_FRAME_AFTER = 1s`：屏幕静止时每 1 秒重复上一帧，保证 RTMP 不因长时间无数据被服务端断开。
- 收到 `BUFFER_FLAG_CODEC_CONFIG` 或 `onOutputFormatChanged` 的 `csd-0/csd-1` 时解析出 SPS/PPS，通过回调交给推流层。
- 运行时控制：
  - 改码率：`MediaCodec.setParameters(PARAMETER_KEY_VIDEO_BITRATE)`；
  - 请求立即关键帧：`PARAMETER_KEY_REQUEST_SYNC_FRAME`，200ms 节流，供发送队列溢出后快速恢复。

### 2.4 推流（`RtmpPublisher`）

自研极简 RTMP 客户端，只实现发布视频所需的最小子集：

1. **握手**：C0/C1/C2 与 S0/S1/S2（简单握手），发送/接收块大小均 4096。
2. **AMF0 命令**：`connect` → `releaseStream` → `FCPublish` → `createStream` → `publish`（流名 = `app/streamName`）。
3. **FLV AVC 封装**：
   - AVC sequence header（`AVCPacketType = 0`）发送 SPS/PPS（Annex-B → AVCC 配置）；
   - 视频帧（`AVCPacketType = 1`）为 AVCC 长度前缀 NALU；
   - 关键帧（`FrameType = 1`）的 payload 中内嵌 SPS/PPS（`NaluUtil.withParamSets`），便于中途加入或解码器重建。

低延迟与拥塞控制：

| 机制 | 实现 |
|---|---|
| 无 Nagle 合并 | `TCP_NODELAY` |
| 小发送缓冲 | `SO_SNDBUF = 32KB` |
| 小队列 | `ArrayBlockingQueue(6)`，只保留最近几帧 |
| 写线程立即 flush | 每帧写出后 flush |
| 溢出策略 | 队列满时丢弃到下一个关键帧（`dropUntilKey`），同时触发 `overflowListener` 让编码器立即请求关键帧 |
| 配置快照 | 每个入队 Entry 快照当时的 AVC config；`writtenConfig` 变化时先补发新的 AVC sequence header，再写帧 |
| 统计 | `sentFrames` / `sentBytes` / `droppedFrames` 原子计数，供状态卡片与自适应 |

### 2.5 旋转与换区不断流

- 监听 `DisplayManager.DisplayListener`（`onDisplayChanged`）与 Android 14+ 的 `VirtualDisplay.Callback.onCapturedContentResize()`，配合约 120ms 防抖，过滤旋转过程中的多次中间尺寸。
- 选区以归一化坐标保存（`[l,t,r,b]` 0~1）；`rotateNorm()` 把旧方向下的选区按 90°/180°/270° 换算到新方向，使选区跟随画面内容旋转。
- 重建步骤：
  1. 复用同一个 `VirtualDisplay`，`resize()` 新尺寸并 `setSurface()` 到新 `GlRenderer`；
  2. 销毁旧编码器与旧渲染器，按新宽高建立新编码器；
  3. **不关闭 `RtmpPublisher`/RTMP 连接**；新编码器产出新的 SPS/PPS 后，队列在下一帧前自动补发 AVC 序列头，关键帧内嵌 SPS/PPS；
  4. MediaMTX 的 H.264 格式更新逻辑识别新参数集并原地更新，在线 WHEP 会话无需重连，浏览器 H.264 解码器原地切分辨率。
- 「更换直播区域」走同一套 `startRebuild()` 重建流程：先把任务退到后台露出下层应用，再弹出框选层；取消则保持原区域。直播不中断。

### 2.6 自适应码率/帧率

`CaptureService.tickOnce()` 每秒执行一次：

- 读取自上次采样以来的发送帧数、字节数与丢帧数，计算丢帧率。
- 丢帧率 > 8%：逐级降档——30→24 fps，码率 × 3/4（下限 700 kbps），再降帧率到 15 fps；同步更新编码器码率与渲染器目标帧率，不重建编码器。
- 连续 5 秒丢帧率 < 1%：逐级升回目标码率/帧率。
- 设置中可关闭自适应（`AppPrefs.adaptive`）。

### 2.7 随机流名与密钥

- 首次启动生成 8 字节随机数（`SecureRandom`）转 16 位十六进制，前缀 `k`，形如 `k3fa9c1d2e4b5a6f7`，作为 RTMP 流名。
- 推流地址 `rtmp://<SERVER_IP>:1935/live/<KEY>`；观看地址 `http://<SERVER_IP>:8889/live/<KEY>`。
- 不知道密钥无法通过 WHEP 或推流访问该路径；设置页可重新生成（直播中禁用）。

## 3. 服务端（MediaMTX）

- 单二进制 + systemd，无 Docker；`install-binary.sh` 下载安装，`apply-config.sh` 应用配置并重启。
- 端口：
  - `1935/tcp` RTMP（App 推流）
  - `8889/tcp` WebRTC/WHEP 信令与内置观看页
  - `8189/udp` WebRTC ICE/DTLS/SRTP 媒体（单端口多路复用）
  - `8888/tcp` HLS（低延迟变体，可选，延迟高于 WHEP）
- 关键配置：
  - `readTimeout: 600s` / `writeTimeout: 600s`：MediaMTX 要求必须大于 0，设为 600s 防止静止画面被踢。
  - `webrtcAllowOrigins: ["*"]`：内置页与跨域 WHEP 拉流。
  - `webrtcIPsFromInterfaces` / `webrtcAdditionalHosts`：控制下发给浏览器的 ICE 候选。普通公网云主机用默认 `yes`；NAT 云主机（网卡仅内网 IP）改为 `no` 并把公网 IP/域名填入 `webrtcAdditionalHosts`。
  - `webrtcICEServers2: []`：不使用 STUN/TURN。
  - `paths.all_others`：不限制路径，所有随机密钥流都可以发布与读取。

**多观众**：MediaMTX 对每个 WHEP 请求单独建立一条 WebRTC 会话，复用同一路 H.264 流转发，不做转码；手机只推一份流，观看人数只增加服务器公网出带宽（默认约 2 Mbps/人）。

## 4. 播放端

- 直接使用 MediaMTX 内置 WHEP 页面：浏览器打开 `http://<SERVER_IP>:8889/live/<KEY>`。
- 纯视频：App 不推音频轨，浏览器无需静音处理。
- 端到端延迟组成（典型值，随网络变化）：
  - 采集到编码：约 1 帧（30fps 约 33ms）+ 编码器延迟 20~50ms
  - 推流网络：手机上行 RTT/2 + 服务端转发
  - 服务端与 WebRTC 抖动缓冲：通常 < 100ms（依赖网络稳定）
  - 浏览器解码与渲染：约 1~3 帧
  - 同城/良好网络下通常 300~700ms；跨网或上行拥塞时自适应当前码率与帧率兜底。

延迟测试页：`server/web/latency-test.html`，从 URL 参数 `?stream=` 读取观看地址（默认 `http://127.0.0.1:8889/live/screen`），手机端打开 `?cam=1` 显示毫秒时钟作为被摄目标。

## 5. 权限与隐私

- App 仅申请：`INTERNET`、`FOREGROUND_SERVICE`、`FOREGROUND_SERVICE_MEDIA_PROJECTION`、`POST_NOTIFICATIONS`、`SYSTEM_ALERT_WINDOW`。
- 不使用 root、不执行 shell 命令、不读写其他应用数据、不申请存储权限。
- 服务器地址、画质参数、流名密钥、上次选区均仅保存在本机 `SharedPreferences`（`screenlive`）。
- 传输链路：RTMP 与 WHEP/HTTP 均为明文协议（未启用 TLS）。需要公网长期使用时可在防火墙限制来源，或自行在 MediaMTX 前加 TLS 反向代理。
