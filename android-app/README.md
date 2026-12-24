# ScreenLive Android App

手机端原生 App：MediaProjection 录屏 → 全屏悬浮框选区域 → OpenGL 裁剪 → MediaCodec 硬件 H.264（默认 CBR 2Mbps / 30fps / GOP 1s，可切预设或改参数）→ 自研 RTMP 客户端推到 `rtmp://<SERVER_IP>:1935/live/<随机密钥>` → 浏览器直接打开 `http://<SERVER_IP>:8889/live/<随机密钥>`（MediaMTX 内置 WHEP 观看页）观看。纯视频、无音频、无第三方依赖（无 AndroidX）。

流名是 App 首次运行生成的随机密钥（`AppPrefs`，形如 `k3fa9c1d2e4b5a6f7`），不知道密钥的人无法观看，也无法向同一路径推流顶替；设置页可重新生成（直播中禁用）。

## 一、构建与运行

**环境**：JDK 17+、Android SDK Platform 37、Build-Tools 36.0.0、Gradle 9.9.4（AGP 9.5.3）。

### 方式 A：Android Studio

1. Android Studio → Open → 选择本目录 `android-app/`。
2. 仓库不含 `gradle-wrapper.jar`（二进制未提交）；首次同步若提示缺少 wrapper，请在 Settings → Build, Execution, Deployment → Build Tools → Gradle 选择 **Use Gradle from: Specified location** 并指向本机 Gradle 9.9.4，或先在终端执行 `gradle wrapper --gradle-version 9.9.4` 生成 wrapper 后重新同步。
3. 配置好 SDK 后 Sync，再 Run ▶ 安装到手机；或 Build → Build APK(s)。

### 方式 B：命令行

```bash
cd android-app
gradle assembleDebug
# 产物：app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

`settings.gradle` 已配置阿里云镜像 + Google/MavenCentral，国内可直接拉取 AGP 依赖。

较旧的 Android Studio 若提示 AGP 版本过高，把根 `build.gradle` 的 AGP 版本降到 Studio 支持的最高版本即可（代码只用 Android SDK 原生 API，不依赖 AGP 特性）。

## 二、首次配置（必做）

1. 打开 **ScreenLive**，滑到下方「高级设置」。
2. 在 **服务器地址** 输入你的服务器公网 IP 或域名（只填地址，如 `live.example.com` 或 `203.0.113.10`，不要带 `http://` 和端口）。
3. 点击「保存设置」。地址只保存在本机，不写死在代码里。
4. 没有填写服务器地址时，「开始直播」会拦截并提示先配置。

## 三、手机上的使用流程

1. 点「开始直播（框选区域）」，首次会依次申请：
   - **显示在其他应用上层**（悬浮框选必需）：跳到系统设置里打开，返回 App。
   - **通知权限**（Android 13+，用于常驻直播状态通知）。
   - **录屏授权**：系统弹窗点「立即开始 / 允许」。
2. 进入全屏框选界面（半透明遮罩）：手指按住拖出一个矩形，**松手即开始直播该区域**；顶部有「取消」。之前框选过会以黄色虚线画出上次区域，并显示「沿用上次区域 WxH」按钮，点它直接开播（选区按当前屏幕方向自动换算）。
3. 开始后可以切到游戏/任意应用，或把 App 隐藏到后台，推流在**前台服务**里继续。
4. 停止直播只有三个手动入口：App 里「停止直播」、通知栏常驻通知上的「停止直播」按钮、点通知回到 App 再点停止。**屏幕旋转不会停止直播**。
5. **旋转屏幕**（横竖屏、甚至上下颠倒）时直播不中断、观看端不重连：App 监听显示方向变化，按旋转角度换算选区（选区跟着画面内容一起转），复用同一个 `VirtualDisplay`（`resize` + `setSurface`），停旧编码器后建立新分辨率编码器，**RTMP 连接与 WHEP 会话保持不变**：新 SPS/PPS 以 AVC 序列头 + 关键帧内嵌 SPS/PPS 的方式写入同一条流，MediaMTX 更新流格式并转发给在线 WebRTC 会话，浏览器解码器原地切分辨率。
6. 状态栏/通知栏常驻直播状态通知：标题 `ScreenLive 直播中`，正文显示 `屏幕分辨率 · 区域大小 · 帧率 · 码率`，带正计时（已直播时长）和「停止直播」按钮。
7. **直播中更换区域**：点主界面「更换直播区域（不中断直播）」，App 自动退到后台露出下层应用，框选新区域松手即切换（取消则保持原区域）；不停止直播、不断开 RTMP/WHEP、不需要重新授权。
8. **主界面实时状态卡片**：每 0.5 秒刷新 `输出分辨率 · 实测fps · 实测码率 · 累计丢帧 · 已推流时长`；未直播时「停止直播 / 更换区域」按钮置灰。
9. **设置与分享**：画质预设（流畅 1.2M/24fps/1280、标准 2M/30fps/1440、高清 4M/30fps/1920）、高级设置（服务器地址、码率 kbps、帧率、输出长边上限、自适应开关）、观看链接/推流地址一键复制、随机密钥重新生成。参数与预设存在 `AppPrefs`（SharedPreferences），下一次开始直播生效。
10. **观看链接**：卡片显示 `流名密钥`、`推流地址`、`观看链接`（MediaMTX 内置 WHEP 页，形如 `http://<SERVER_IP>:8889/live/k3fa9c1d2e4b5a6f7`），「复制观看链接 / 复制推流地址」一键复制；浏览器直接打开即可观看，支持多人同时打开。

## 四、延迟优先的设计点

- **采集**：`MediaProjection` + `VirtualDisplay` 整屏镜像到 `SurfaceTexture`（只取最新帧）。
- **裁剪**：OpenGL ES 把框选区域直接画到编码器输入 Surface，输出分辨率 = 框选区域大小（自动取偶数），不二次缩放整屏。
- **编码**：`MediaCodec` 硬件 H.264，`COLOR_FormatSurface`、CBR 2Mbps、30fps、1 秒一个 IDR、无 B 帧；`repeat-previous-frame-after=1s`（静止画面每 1 秒重复上一帧，RTMP 不断流）。`GlRenderer.drawFrame` 在 `updateTexImage` 之后按 33ms 节流，把 60fps 屏幕回调真正限制到 30fps 再送编码器。
- **传输**：自研极简 RTMP（握手 / connect / createStream / publish / FLV AVC），`TCP_NODELAY`、32KB 发送缓冲、发送队列 6 帧、每帧立即 flush、队列满时丢弃非关键帧直到下一个关键帧。
- **溢出要关键帧**：`RtmpPublisher.setOverflowListener` 在队列满丢帧时回调 `H264Encoder.requestKeyFrame()`（`PARAMETER_KEY_REQUEST_SYNC_FRAME`，200ms 节流），丢帧后快速恢复。
- **自适应码率/帧率**：`CaptureService.tickOnce()` 每秒统计已发送帧/字节/丢帧；丢帧率 >8% 时逐级下调（30→24fps，码率 ×3/4 最低 700kbps，再降 fps 至 15）；连续 5 秒丢帧率 <1% 再逐步升回。码率经 `PARAMETER_KEY_VIDEO_BITRATE` 在线改，帧率经 `GlRenderer.setTargetFps()` 改限流阈值，都不重建编码器。
- **输出分辨率上限**：框选区域很大时按长边上限（默认 1440，可在设置改，0=不限）等比缩小输出，`GlRenderer` 仍从原始像素裁剪区域采样。
- **节流稳定**：`GlRenderer` 限流阈值留 15% 容差，避免 60Hz 屏幕在 33.3ms 附近抖动连丢两帧掉到 20fps。
- **播放端**：浏览器直接打开 MediaMTX 内置 WHEP 观看页 `http://<SERVER_IP>:8889/live/<随机密钥>`（纯视频、无音频），不依赖任何自建页面。
- **无重连旋转**：`DisplayManager.DisplayListener` + Android 14 `onCapturedContentResize` 触发防抖检测；`rotateNorm()` 做 90/180/270 归一化选区换算；`VirtualDisplay.resize()` + `setSurface()` 换到新方向的新渲染器；**`RtmpPublisher` 不在旋转时断开**，每一帧入队时快照当前 SPS/PPS 配置，配置变化后的首帧自动补发新的 AVC 序列头，关键帧 payload 内嵌 SPS/PPS（`NaluUtil.withParamSets`），MediaMTX 据此更新流格式，在线 WHEP 会话不重连即切分辨率。
- **通知栏状态**：`IMPORTANCE_DEFAULT` 常驻 channel（静音无震动）、`FOREGROUND_SERVICE_IMMEDIATE`、`setUsesChronometer(true)` 显示直播时长、`addAction` 提供「停止直播」按钮。

## 五、要调帧率/画质改哪里

直接在 App 主界面改，不用重新打包：

- **画质预设**：流畅（1.2Mbps / 24fps / 长边 1280）、标准（2Mbps / 30fps / 1440）、高清（4Mbps / 30fps / 1920）。
- **高级设置**：服务器地址、码率 kbps（300～12000）、帧率（10～60）、输出长边上限（0 不限，360～4096）、自适应码率开关；点「保存设置」。
- 以上参数存 `AppPrefs`（SharedPreferences），下一次开始直播生效（直播中自适应调节即时生效）。
- 代码里的默认值在 `AppPrefs.java` 与 `StreamConfig.java`（仅作默认与说明用）。

## 六、已知边界

- 锁屏/息屏后抓到黑屏，需保持亮屏解锁。
- 带 `FLAG_SECURE` 的界面（部分游戏登录页、银行/支付页等）被系统禁止录屏，画面为黑色，App 层无解。
- 首次使用必须手动授予「显示在其他应用上层」与系统录屏授权（Android 安全限制，每次录屏需确认）。
- 第三方 App 的自动旋转/分屏会让屏幕尺寸变化：自动旋转已改为跟随旋转（直播不停止，方向与选区同步）；分屏/小窗尺寸变化同样走这套重建逻辑，若系统不分派 `onDisplayChanged`（个别 ROM），请反馈。
- 推流（1935）与观看（8889）端口当前为固定值；如服务器改用其他端口，请同步修改 `AppPrefs.java` 的端口常量或扩展设置项。

## 七、文件结构

```
android-app/
├── settings.gradle / build.gradle / gradle.properties
├── gradle/wrapper/gradle-wrapper.properties
└── app/
    ├── build.gradle
    └── src/main/
        ├── AndroidManifest.xml
        └── java/com/screenlive/app/
            ├── MainActivity.java        主界面：权限流程、实时状态卡片、设置（含服务器地址）、预设、分享链接
            ├── CaptureService.java      前台服务：投影/框选/管线编排/旋转与换区重建/自适应码率
            ├── RegionOverlayView.java   全屏框选悬浮层（含「沿用上次区域」按钮）
            ├── GlRenderer.java          EGL + OES 纹理裁剪绘制、目标帧率限流
            ├── H264Encoder.java         MediaCodec H.264 编码、在线改码率/请求关键帧
            ├── RtmpPublisher.java       极简 RTMP 发布客户端、发送/丢帧统计、溢出回调
            ├── NaluUtil.java            H.264 Annex-B/AVCC 与 AVC config
            ├── AppPrefs.java            SharedPreferences：服务器/参数/预设/随机流名密钥/上次选区
            └── StreamConfig.java        默认参数常量
```
