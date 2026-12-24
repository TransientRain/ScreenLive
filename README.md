# ScreenLive

把手机屏幕的任意矩形区域，以 **低于 1 秒的延迟** 无声共享到浏览器。

- **Android App**：全屏拖拽框选区域 → 硬件 H.264 编码 → 自研 RTMP 客户端推流，纯视频无音频、无第三方 SDK、无 root 依赖。
- **服务端**：MediaMTX 单二进制，RTMP 收流 + WHEP（WebRTC）分发。
- **观看端**：浏览器直接打开 `http://<SERVER_IP>:8889/live/<STREAM_KEY>`，无需插件、无需额外页面，支持多人同时观看。

> 所有文档与代码中的 `<SERVER_IP>` 均为占位符，请替换为你自己的服务器地址；项目不包含任何真实服务器地址或个人信息。

## 特性

| 能力 | 说明 |
|---|---|
| 区域自选 | 全屏悬浮层拖框选择区域；记住上次选区，下次一键沿用；直播中可重新框选不中断 |
| 旋转不断流 | 横竖屏/倒置旋转时选区跟随画面内容旋转，RTMP 与观看会话不重连（同一连接切换 SPS/PPS） |
| 延迟优先 | 无音频、无 B 帧、1 秒 GOP、零抖动缓冲、32KB 发送缓冲、6 帧发送队列、溢出丢帧到关键帧 |
| 拥塞自适应 | 丢帧率超过阈值自动降帧率/码率，恢复后自动升回；不重建编码器 |
| 画质可调 | 流畅 / 标准 / 高清三档预设 + 码率、帧率、输出长边上限、自适应开关 |
| 后台继续 | 前台服务 + 常驻通知栏状态，切应用/隐藏界面不停止，只有手动停止或系统收回录屏授权才结束 |
| 随机流名 | 首次运行生成随机流名密钥（形如 `k3fa9c1d2e4b5a6f7`），防止随意观看与流名被占 |
| 多观众 | 单路推流，MediaMTX 为每个 WHEP 请求独立建立会话并复用同一路 H.264，人数只受服务器出带宽限制 |

## 架构

```mermaid
flowchart LR
    subgraph Phone["Android App（手机）"]
        A["MediaProjection<br/>整屏采集"] --> B["VirtualDisplay<br/>SurfaceTexture"]
        B --> C["GlRenderer<br/>OpenGL ES 裁剪/缩放 + 帧率限流"]
        C --> D["H264Encoder<br/>MediaCodec 硬件 H.264"]
        D --> E["RtmpPublisher<br/>自研 RTMP / FLV AVC"]
    end
    E -- "RTMP 1935/tcp" --> F["MediaMTX<br/>RTMP → WHEP/HLS<br/>UDP 8189"]
    F -- "WHEP 8889/tcp + WebRTC 8189/udp" --> G1["浏览器观众 1"]
    F -- "同一路流" --> G2["浏览器观众 2"]
    F -- "同一路流" --> G3["浏览器观众 N"]
```

详细原理、协议细节与设计取舍见 [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)。

## 目录结构

```
screen-live/
├── README.md                    本文件
├── LICENSE                      MIT
├── .github/workflows/
│   └── android-build.yml        推送/手动触发自动构建 debug APK
├── docs/
│   ├── ARCHITECTURE.md          采集/编码/推流/服务端/播放端原理
│   └── DEPLOY.md                服务器部署、端口、配置与排障
├── server/
│   ├── install-binary.sh        安装 MediaMTX 二进制并注册 systemd（不使用 Docker）
│   ├── apply-config.sh          应用 mediamtx.yml 并重启服务
│   ├── mediamtx.yml             RTMP 1935 / WHEP 8889 / UDP 8189 / HLS 8888
│   └── web/
│       └── latency-test.html    端到端延迟测试页（可选）
└── android-app/
    ├── README.md                App 使用与开发说明
    ├── build.gradle / settings.gradle / gradle.properties
    ├── gradle/                  Gradle 配置（仓库不含 gradle-wrapper.jar，见构建说明）
    └── app/src/main/
        ├── AndroidManifest.xml
        └── java/com/screenlive/app/
            ├── MainActivity.java        主界面、权限流程、状态卡片、设置与分享
            ├── CaptureService.java      前台服务：投影/框选/管线编排/旋转与换区/自适应
            ├── RegionOverlayView.java   全屏框选悬浮层
            ├── GlRenderer.java          OpenGL ES 裁剪/缩放、帧率限流
            ├── H264Encoder.java         MediaCodec H.264 编码、在线改码率/请求关键帧
            ├── RtmpPublisher.java       RTMP 握手/AMF0/FLV AVC 推流客户端
            ├── NaluUtil.java            H.264 Annex-B / AVCC / SPS PPS 工具
            ├── AppPrefs.java            SharedPreferences：服务器/参数/预设/密钥/选区
            └── StreamConfig.java        默认参数常量
```

## 快速开始

### 1. 部署服务器

一台有公网 IP 的 Linux 主机（amd64/arm64，systemd）。安全组/防火墙放行 `1935/tcp`、`8889/tcp`、`8189/udp`（`8888/tcp` 仅 HLS 需要）。

```bash
scp -r screen-live/server root@<SERVER_IP>:/opt/screen-live-server
ssh root@<SERVER_IP>
cd /opt/screen-live-server
chmod +x install-binary.sh apply-config.sh
sudo ./install-binary.sh          # 首次：下载 MediaMTX 到 /opt/mediamtx 并注册 systemd
sudo ./apply-config.sh            # 应用 mediamtx.yml 并重启
```

NAT 型云主机（网卡只有内网地址）需要在 `server/mediamtx.yml` 中把 `webrtcIPsFromInterfaces` 设为 `no`，并在 `webrtcAdditionalHosts` 填入 `["<你的公网IP或域名>"]`，详见 [docs/DEPLOY.md](docs/DEPLOY.md)。

### 2. 安装并配置 App

- **方式 A（推荐）**：Android Studio 打开 `android-app/`，配置 JDK 17+、Android SDK Platform 37 与 Build-Tools 36.0.0，Build → Build APK(s)（或直接 Run 到手机）。
- **方式 B**：命令行使用 Gradle 9.9.4：

  ```bash
  cd android-app
  gradle assembleDebug          # 产物 app/build/outputs/apk/debug/app-debug.apk
  ```

- **方式 C**：推送到 GitHub 后，在 Actions 中运行 `Build debug APK`，下载 `ScreenLive-debug-apk` 构件。

> 仓库不包含 `gradle-wrapper.jar` 二进制与 APK，需按上面方式自行构建；也可以在本机执行一次 `gradle wrapper --gradle-version 9.9.4` 生成 wrapper 后用 `./gradlew assembleDebug`。

打开 App：

1. 在页面下方「高级设置」填写 **服务器地址**（只填公网 IP 或域名，如 `live.example.com`，不要带 `http://` 和端口），点击「保存设置」。地址只保存在本机。
2. 点「开始直播（框选区域）」，按提示授予「显示在其他应用上层」、通知、录屏权限。
3. 拖出要共享的矩形，松手即开始推流；主界面会显示推流地址、观看地址与流名密钥，可一键复制。

### 3. 观看

浏览器（电脑/手机均可）打开 App 主界面显示的观看链接：

```
http://<SERVER_IP>:8889/live/<STREAM_KEY>
```

可同时发给多人打开，互不影响。App 内「重新生成密钥」会立即作废旧链接。

## 画质参数

| 预设 | 码率 | 帧率 | 输出长边上限 |
|---|---|---|---|
| 流畅 | 1.2 Mbps | 24 fps | 1280 px |
| 标准（默认） | 2 Mbps | 30 fps | 1440 px |
| 高清 | 4 Mbps | 30 fps | 1920 px |

高级设置支持：码率 300～12000 kbps、帧率 10～60 fps、长边上限 0（不限）或 360～4096 px、自适应开关。参数在下一场直播开始时生效（自适应调节在直播中实时生效）。

## 延迟设计摘要

1. **采集**：`MediaProjection` + `VirtualDisplay` 镜像到 `SurfaceTexture`，只取最新帧。
2. **裁剪**：`GlRenderer` 直接按框选区域采样绘制到编码器 Surface，并做长边上限缩放。
3. **编码**：`MediaCodec` 硬件 H.264，CBR、Baseline、无 B 帧、GOP 1 秒、静止每 1 秒重复上一帧保活。
4. **节流**：`drawFrame` 在 `updateTexImage` 后按目标帧率节流（留 15% 容差），避免 60Hz 屏幕回灌灌满编码器。
5. **推流**：`TCP_NODELAY`、32KB 发送缓冲、6 帧队列、每帧立即写出；队列满时丢弃到下一个关键帧并立即向编码器请求关键帧（200ms 节流）。
6. **服务端**：MediaMTX 只做协议转发，不转码；`readTimeout/writeTimeout: 600s` 防止静止画面被踢。
7. **播放端**：MediaMTX 内置 WHEP 页面基于 WebRTC，低抖动缓冲接收，纯视频无音频。

更多细节见 [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)。

## 常见问题

| 现象 | 处理 |
|---|---|
| 浏览器一直转圈 / WHEP 404 | 先确认 App 已开始推流且密钥一致；NAT 云主机按 [docs/DEPLOY.md](docs/DEPLOY.md) 配置 `webrtcAdditionalHosts`；确认 `8189/udp` 已放行 |
| 曾看到画面但播放中断 | 服务器 `readTimeout` 需大于 0（默认配置 600s）；确认 App 未被系统终止、手机未息屏锁屏 |
| 延迟明显高于 1 秒 | 检查手机上行带宽与丢帧统计；降低码率/分辨率预设；确认观看端不是 HLS（8888 端口延迟更高） |
| 多观众卡顿 | 先看服务器公网出带宽：默认 2 Mbps/人，10 人约 20 Mbps；带宽不足时降低 App 码率或升级服务器带宽 |
| 游戏/支付页面黑屏 | 系统 `FLAG_SECURE` 禁止录屏，属于系统限制，MediaProjection 无法采集 |
| 换了服务器 / 域名 | 在 App「高级设置」更新服务器地址并保存；服务器端同步配置 `webrtcAdditionalHosts` |

## 已知限制

- 需要保持手机亮屏解锁；息屏/锁屏后采集不到有效画面。
- 受系统 `FLAG_SECURE` 保护的界面（部分游戏登录页、银行/支付应用）录制为黑色。
- 首次使用需手动授予悬浮窗与系统录屏授权（每次录屏系统都会确认）。
- 观看链接不内置账号鉴权，知道链接即可观看；不要把含密钥的链接公开发布。
- 当前传输为明文 RTMP/HTTP（3xxx 端口），对公网播放时按需自行加防火墙白名单或反向代理 TLS。

## 开发与贡献

- 语言：Java 11 源码级别，Android SDK 原生 API，无 AndroidX / 无第三方依赖。
- 构建：AGP 9.5.3、Gradle 9.9.4、compileSdk 37、minSdk 26、targetSdk 34。
- 代码包名：`com.screenlive.app`。

欢迎提交 Issue / PR。提交前请确保不包含任何真实的服务器地址、密钥、账号或个人信息。

## License

[MIT](LICENSE)
