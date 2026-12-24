package com.screenlive.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.Icon;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.Gravity;
import android.view.WindowManager;

/**
 * 前台服务：悬浮窗框选区域 → MediaProjection 采集整屏 → OpenGL 裁剪区域 → MediaCodec H.264
 * → 自研 RTMP 推到 App 设置里的服务器 + 随机流名密钥。
 *
 * 直播特性：
 *  - 旋转 / 更换区域：不停止直播、不断开 RTMP 连接，只重建采集编码侧，新 SPS/PPS 走同一条流；
 *  - 队列溢出立即向编码器要关键帧（A1）；自适应码率/帧率（A2）；输出长边上限（A3）；
 *  - 记住上次选区（U1）；直播中可重新框选区域（U2）；实时状态供主界面卡片展示（U3）。
 */
public final class CaptureService extends Service {
    public static final String ACTION_START = "com.screenlive.app.action.START";
    public static final String ACTION_STOP = "com.screenlive.app.action.STOP";
    public static final String ACTION_CHANGE_REGION = "com.screenlive.app.action.CHANGE_REGION";
    public static final String ACTION_STATE = "com.screenlive.app.action.STATE";
    public static final String EXTRA_STATE = "state";
    public static final String EXTRA_RESULT_CODE = "result_code";
    public static final String EXTRA_RESULT_DATA = "result_data";

    public static volatile String LAST_STATE = "未开始";
    /** 供主界面状态卡片轮询（U3）。 */
    public static volatile boolean LIVE = false;
    public static volatile String LIVE_INFO = "";
    public static volatile long LIVE_SINCE = 0;

    private static final String CHANNEL_ID = "screenlive_stream_v2";
    private static final int NOTIF_ID = 1001;
    private static final int MIN_BITRATE = 700_000;

    private final Object lock = new Object();
    private Handler main;
    private MediaProjectionManager mpm;
    private WindowManager wm;
    private DisplayManager dm;
    private AppPrefs prefs;

    private MediaProjection projection;
    private int resultCode;
    private Intent resultData;

    private RegionOverlayView overlayView;
    private boolean overlayShown;
    private boolean selecting;

    // 会话参数（启动时从 AppPrefs 快照，直播中保持不变）
    private String host = AppPrefs.DEFAULT_HOST;
    private int port = AppPrefs.DEFAULT_PORT;
    private String appName = AppPrefs.DEFAULT_APP;
    private String streamName = StreamConfig.STREAM_KEY;
    private int targetBitrate = AppPrefs.DEFAULT_BITRATE;
    private int targetFps = AppPrefs.DEFAULT_FPS;
    private int keyInterval = AppPrefs.DEFAULT_GOP;
    private int maxLongEdge = AppPrefs.DEFAULT_MAX_EDGE;
    private boolean adaptiveEnabled = true;

    // 自适应码率的当前运行值（A2）
    private volatile int curBitrate = AppPrefs.DEFAULT_BITRATE;
    private volatile int curFps = AppPrefs.DEFAULT_FPS;
    private long lastKeyReqMs;
    private int goodTicks;
    private long lastCtrlNs, lastCtrlSent, lastCtrlBytes, lastCtrlDrops;
    private int notifyTick;

    /** 一次采集管线（不含 RTMP 发布：发布连接在旋转/换区时保持不断）。 */
    private static final class Pipeline {
        final int seq;
        final VirtualDisplay vd;
        final GlRenderer gl;
        final H264Encoder enc;
        final int dispW, dispH, dpi, rotation;
        final Rect crop;
        final int outW, outH;
        /** 选区在当前屏幕方向下的归一化坐标（0..1） */
        final float nL, nT, nR, nB;

        Pipeline(int seq, VirtualDisplay vd, GlRenderer gl, H264Encoder enc,
                 int dispW, int dispH, int dpi, int rotation, Rect crop, int outW, int outH,
                 float nL, float nT, float nR, float nB) {
            this.seq = seq;
            this.vd = vd;
            this.gl = gl;
            this.enc = enc;
            this.dispW = dispW;
            this.dispH = dispH;
            this.dpi = dpi;
            this.rotation = rotation;
            this.crop = crop;
            this.outW = outW;
            this.outH = outH;
            this.nL = nL;
            this.nT = nT;
            this.nR = nR;
            this.nB = nB;
        }
    }

    private Pipeline pipe;
    private RtmpPublisher publisher;
    private int seqCounter;
    private volatile boolean capturing;
    private Thread startThread;
    private int generation;
    private boolean shuttingDown;
    private boolean rotating;

    private volatile boolean live;
    private volatile String liveDetail = "";
    private volatile String liveState = "";
    private volatile String statusText = "未开始";
    private volatile long liveSinceMs;

    /** 旋转检测防抖（系统一次旋转会连发多个 onDisplayChanged）。 */
    private final Runnable rotateCheck = this::checkRotation;

    /** 每秒统计一次：实时 fps/码率/丢帧 + 自适应码率。 */
    private final Runnable ctrlTick = new Runnable() {
        @Override
        public void run() {
            boolean keep;
            synchronized (lock) {
                keep = capturing && !shuttingDown;
            }
            if (!keep) return;
            try {
                tickOnce();
            } catch (Throwable ignore) {
            }
            main.postDelayed(this, 1000);
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        prefs = AppPrefs.get(this);
        main = new Handler(Looper.getMainLooper());
        mpm = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
        wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        dm = (DisplayManager) getSystemService(DISPLAY_SERVICE);
        createChannel();
        dm.registerDisplayListener(new DisplayManager.DisplayListener() {
            @Override
            public void onDisplayAdded(int displayId) {}

            @Override
            public void onDisplayRemoved(int displayId) {}

            @Override
            public void onDisplayChanged(int displayId) {
                if (displayId != Display.DEFAULT_DISPLAY) return;
                scheduleRotationCheck();
            }
        }, main);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;
        if (ACTION_STOP.equals(action)) {
            shutdownAll("已停止");
            return START_NOT_STICKY;
        }
        if (ACTION_CHANGE_REGION.equals(action)) {
            main.post(this::beginChangeRegion);
            return START_NOT_STICKY;
        }
        if (ACTION_START.equals(action)) {
            loadPrefsSnapshot();
            startForegroundCompat("准备框选区域…");
            if (intent.hasExtra(EXTRA_RESULT_DATA)) {
                resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0);
                resultData = intent.getParcelableExtra(EXTRA_RESULT_DATA);
            }
            main.post(() -> {
                synchronized (lock) {
                    shuttingDown = false;
                    generation++;
                    liveSinceMs = 0;
                }
                beginSession();
            });
            return START_NOT_STICKY;
        }
        return START_NOT_STICKY;
    }

    private void loadPrefsSnapshot() {
        prefs = AppPrefs.get(this);
        host = prefs.host();
        port = prefs.port();
        appName = prefs.app();
        streamName = prefs.token();
        targetBitrate = prefs.bitrate();
        targetFps = prefs.fps();
        keyInterval = prefs.gop();
        maxLongEdge = prefs.maxEdge();
        adaptiveEnabled = prefs.adaptive();
        curBitrate = targetBitrate;
        curFps = targetFps;
        goodTicks = 0;
    }

    // ------------------------------------------------------------------ selection / overlay

    private void beginSession() {
        if (resultData == null || mpm == null) {
            shutdownAll("未获得录屏授权");
            return;
        }
        synchronized (lock) {
            teardownPipelineLocked();
        }
        removeOverlay();
        // 每次开始都用新的授权创建新的 MediaProjection（Android 14+ 一个授权只能开一个 VirtualDisplay）
        MediaProjection old = projection;
        projection = null;
        if (old != null) {
            try {
                old.stop();
            } catch (Throwable ignore) {
            }
        }
        try {
            final MediaProjection p = mpm.getMediaProjection(resultCode, resultData);
            if (p == null) {
                shutdownAll("获取录屏授权失败（授权已失效，请重新点开始）");
                return;
            }
            projection = p;
            p.registerCallback(new MediaProjection.Callback() {
                @Override
                public void onStop() {
                    main.post(() -> {
                        if (!shuttingDown && projection == p) shutdownAll("录屏授权已结束");
                    });
                }

                @Override
                public void onCapturedContentResize(int width, int height) {
                    // Android 14+：屏幕旋转/尺寸变化时系统会回调，走同一套防抖检测
                    scheduleRotationCheck();
                }
            }, main);
        } catch (Throwable t) {
            shutdownAll("获取录屏授权失败: " + msg(t));
            return;
        }
        showOverlay(false);
    }

    /** U2：直播中重新框选区域，不停止直播、不断开连接。 */
    private void beginChangeRegion() {
        boolean can;
        synchronized (lock) {
            can = capturing && !shuttingDown && pipe != null && !rotating;
        }
        if (!can) {
            postState("未在直播，无法更换区域");
            return;
        }
        if (overlayShown || selecting) return;
        // 稍等一下，让主界面退到后台、下层应用（游戏等）先露出来，再弹框选层
        main.postDelayed(() -> {
            boolean canNow;
            synchronized (lock) {
                canNow = capturing && !shuttingDown && pipe != null && !rotating;
            }
            if (canNow && !overlayShown && !selecting) showOverlay(true);
        }, 400);
    }

    private void showOverlay(final boolean forChange) {
        if (overlayShown) return;
        selecting = true;
        final int myGen = currentGeneration();

        // U1：非换区模式下，如保存过上次选区，预先按当前方向换算并显示「沿用上次区域」
        float[] prevNorm = null;
        String reuseLabel = null;
        if (!forChange) {
            float[] saved = prefs.lastRegionNorm();
            if (saved != null && saved[2] > saved[0] && saved[3] > saved[1]) {
                Display d = dm.getDisplay(Display.DEFAULT_DISPLAY);
                if (d != null) {
                    int curRot = d.getRotation();
                    prevNorm = rotateNorm(saved[0], saved[1], saved[2], saved[3], prefs.lastRegionRotation(), curRot);
                    DisplayMetrics mm = new DisplayMetrics();
                    d.getRealMetrics(mm);
                    int[] px = pixelRegion(prevNorm, mm.widthPixels, mm.heightPixels);
                    reuseLabel = "沿用上次区域 " + px[2] + "x" + px[3];
                }
            }
        }
        String hint = forChange ? "拖动框选新的直播区域，松手切换（点取消保持当前区域）" : "拖动框选要直播的区域，松手开始";

        overlayView = new RegionOverlayView(this, new RegionOverlayView.Listener() {
            @Override
            public void onRegion(Rect rect, int vw, int vh) {
                float[] norm = normFromRect(rect, vw, vh);
                main.post(() -> {
                    if (myGen != currentGeneration()) return;
                    selecting = false;
                    removeOverlay();
                    if (forChange) changeRegionNorm(norm);
                    else startCaptureNormAsync(norm);
                });
            }

            @Override
            public void onReuse() {
                main.post(() -> {
                    if (myGen != currentGeneration()) return;
                    selecting = false;
                    removeOverlay();
                    float[] saved = prefs.lastRegionNorm();
                    if (saved == null) {
                        if (!forChange) shutdownAll("已取消");
                        return;
                    }
                    Display d = dm.getDisplay(Display.DEFAULT_DISPLAY);
                    int curRot = d == null ? 0 : d.getRotation();
                    float[] norm = rotateNorm(saved[0], saved[1], saved[2], saved[3], prefs.lastRegionRotation(), curRot);
                    if (forChange) changeRegionNorm(norm);
                    else startCaptureNormAsync(norm);
                });
            }

            @Override
            public void onCancel() {
                main.post(() -> {
                    if (myGen != currentGeneration()) return;
                    selecting = false;
                    removeOverlay();
                    if (forChange) {
                        if (live) {
                            postState(liveState);
                            notifyLive(liveDetail);
                        }
                    } else {
                        shutdownAll("已取消");
                    }
                });
            }
        }, prevNorm, reuseLabel, hint);

        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                        ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                        : WindowManager.LayoutParams.TYPE_PHONE,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                        | WindowManager.LayoutParams.FLAG_LAYOUT_INSET_DECOR,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.x = 0;
        lp.y = 0;
        if (Build.VERSION.SDK_INT >= 30) {
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        }
        try {
            wm.addView(overlayView, lp);
            overlayShown = true;
            if (forChange) {
                postState("请框选新的直播区域（当前直播继续）");
            } else {
                postState(prevNorm == null ? "请拖动框选要直播的区域，松手开始" : "拖动框选新区域，或点「沿用上次区域」直接开播");
                notifyStatus("请框选要直播的区域");
            }
        } catch (Throwable t) {
            overlayShown = false;
            overlayView = null;
            selecting = false;
            if (forChange) {
                main.post(() -> {
                    if (live) {
                        postState(liveState);
                        notifyLive(liveDetail);
                    }
                });
            } else {
                shutdownAll("悬浮窗添加失败（检查“显示在其他应用上表层”权限）: " + msg(t));
            }
        }
    }

    private void removeOverlay() {
        if (!overlayShown || overlayView == null) return;
        try {
            wm.removeView(overlayView);
        } catch (Throwable ignore) {
        }
        overlayShown = false;
        overlayView = null;
    }

    private int currentGeneration() {
        synchronized (lock) {
            return generation;
        }
    }

    private int nextSeq() {
        synchronized (lock) {
            return ++seqCounter;
        }
    }

    // ------------------------------------------------------------------ capture pipeline

    private RtmpPublisher openPublisher(final int myGen, int attempts) throws Exception {
        if (host == null || host.isEmpty()) throw new IllegalStateException("未配置服务器地址，请在 App 高级设置中填写");
        Throwable last = null;
        for (int i = 0; i < attempts; i++) {
            if (myGen != currentGeneration()) throw new IllegalStateException("已取消");
            RtmpPublisher p = new RtmpPublisher(host, port, appName, streamName,
                    new RtmpPublisher.Listener() {
                        @Override
                        public void onState(String state) {
                            postState(state);
                        }

                        @Override
                        public void onError(String err) {
                            main.post(() -> onPublisherError(myGen, "推流中断: " + err));
                        }
                    });
            // A1：队列溢出时立刻向当前编码器要关键帧
            p.setOverflowListener(this::requestKeyFrameThrottled);
            try {
                p.connect();
                p.startWriter();
                return p;
            } catch (Throwable t) {
                last = t;
                try {
                    p.close();
                } catch (Throwable ignore) {
                }
                if (i + 1 < attempts) {
                    try {
                        Thread.sleep(140L * (i + 1));
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("已取消");
                    }
                }
            }
        }
        throw new IllegalStateException("连接服务器失败: " + (last == null ? "unknown" : msg(last)));
    }

    private void requestKeyFrameThrottled() {
        long now = System.currentTimeMillis();
        if (now - lastKeyReqMs < 200) return;
        lastKeyReqMs = now;
        Pipeline p;
        synchronized (lock) {
            p = pipe;
        }
        if (p != null) p.enc.requestKeyFrame();
    }

    private void startCaptureNormAsync(final float[] norm) {
        final int myGen = currentGeneration();
        postState("连接服务器…");
        notifyStatus("正在连接服务器…");
        startThread = new Thread(() -> {
            RtmpPublisher pub = null;
            H264Encoder enc = null;
            GlRenderer gl = null;
            VirtualDisplay vd = null;
            final int seq = nextSeq();
            try {
                Display display = dm.getDisplay(Display.DEFAULT_DISPLAY);
                DisplayMetrics metrics = new DisplayMetrics();
                display.getRealMetrics(metrics);
                final int dispW = metrics.widthPixels;
                final int dispH = metrics.heightPixels;
                final int dpi = metrics.densityDpi;
                final int rotation = display.getRotation();

                final int[] px = pixelRegion(norm, dispW, dispH);
                final int ew = px[2], eh = px[3];
                final Rect crop = new Rect(px[0], px[1], px[0] + ew, px[1] + eh);
                // A3：输出长边不超过上限，等比缩小（编码更轻、同码率下更清晰）
                final int[] out = outSize(ew, eh, maxLongEdge);
                final float nL = clamp01(norm[0]), nT = clamp01(norm[1]), nR = clamp01(norm[2]), nB = clamp01(norm[3]);

                final RtmpPublisher fpub = openPublisher(myGen, 2);
                pub = fpub;
                if (myGen != currentGeneration()) throw new IllegalStateException("已取消");

                final H264Encoder fenc = new H264Encoder(out[0], out[1], curBitrate, curFps, keyInterval,
                        new H264Encoder.Callback() {
                            @Override
                            public void onConfig(byte[] sps, byte[] pps) {
                                fpub.setAvcConfig(NaluUtil.buildAvcConfig(sps, pps));
                            }

                            @Override
                            public void onFrame(byte[] data, long ptsUs, boolean key) {
                                fpub.offer(new RtmpPublisher.Frame(data, ptsUs, key));
                            }

                            @Override
                            public void onError(String message) {
                                main.post(() -> onPipelineError(myGen, seq, "编码器错误: " + message));
                            }
                        });
                enc = fenc;
                fenc.start();

                final GlRenderer fgl = new GlRenderer(fenc.getInputSurface(), dispW, dispH, crop, out[0], out[1]);
                fgl.setTargetFps(curFps);
                gl = fgl;
                fgl.start();
                if (myGen != currentGeneration() || projection == null) throw new IllegalStateException("已取消");

                vd = projection.createVirtualDisplay("ScreenLive", dispW, dispH, dpi,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, fgl.getInputSurface(), null, null);

                final Pipeline p = new Pipeline(seq, vd, fgl, fenc, dispW, dispH, dpi, rotation, crop, out[0], out[1],
                        nL, nT, nR, nB);
                synchronized (lock) {
                    if (myGen != currentGeneration() || shuttingDown) throw new IllegalStateException("已取消");
                    pipe = p;
                    publisher = fpub;
                    capturing = true;
                }
                // 所有权已交给服务和 Pipeline
                pub = null;
                enc = null;
                gl = null;
                vd = null;

                prefs.saveRegion(new float[]{nL, nT, nR, nB}, rotation);
                if (liveSinceMs == 0) {
                    liveSinceMs = System.currentTimeMillis();
                    LIVE_SINCE = liveSinceMs;
                }
                resetCtrlStats();
                liveDetail = dispW + "x" + dispH + " · 区域 " + out[0] + "x" + out[1] + " · " + curFps + "fps";
                liveState = "直播中  " + out[0] + "x" + out[1] + "  " + curFps + "fps  " + (curBitrate / 1000) + "kbps";
                LIVE = true;
                LIVE_INFO = out[0] + "x" + out[1] + " · 连接中…";
                notifyLive(liveDetail);
                postState(liveState);
                main.removeCallbacks(ctrlTick);
                main.postDelayed(ctrlTick, 1000);
                // 启动期间如果屏幕已经转过，这里补一次同步
                main.postDelayed(this::checkRotation, 80);
            } catch (Throwable t) {
                safeRelease(vd, gl, enc);
                if (pub != null) {
                    try {
                        pub.close();
                    } catch (Throwable ignore) {
                    }
                }
                final String m = msg(t);
                main.post(() -> {
                    if (myGen != currentGeneration()) return;
                    if (capturing) {
                        onPipelineError(myGen, seq, "启动失败: " + m);
                    } else {
                        shutdownAll("启动失败: " + m);
                    }
                });
            }
        }, "sl-start");
        startThread.start();
    }

    private void onPipelineError(int gen, int seq, String message) {
        if (gen != currentGeneration()) return;
        synchronized (lock) {
            if (shuttingDown) return;
            if (pipe == null || pipe.seq != seq) return;
        }
        shutdownAll(message);
    }

    private void onPublisherError(int gen, String message) {
        if (gen != currentGeneration()) return;
        synchronized (lock) {
            if (shuttingDown || !capturing) return;
        }
        shutdownAll(message);
    }

    // ------------------------------------------------------------------ 实时统计 + 自适应码率（A2）

    private void resetCtrlStats() {
        lastCtrlNs = 0;
        lastCtrlSent = 0;
        lastCtrlBytes = 0;
        lastCtrlDrops = 0;
        goodTicks = 0;
        notifyTick = 0;
    }

    private void tickOnce() {
        final Pipeline p;
        final RtmpPublisher pub;
        synchronized (lock) {
            p = pipe;
            pub = publisher;
        }
        if (p == null || pub == null) return;
        long now = System.nanoTime();
        long sent = pub.getSentFrames();
        long bytes = pub.getSentBytes();
        long drops = pub.getDroppedFrames();
        if (lastCtrlNs == 0) {
            lastCtrlNs = now;
            lastCtrlSent = sent;
            lastCtrlBytes = bytes;
            lastCtrlDrops = drops;
            return;
        }
        double dt = (now - lastCtrlNs) / 1e9;
        if (dt < 0.5) return;
        long dSent = sent - lastCtrlSent;
        long dBytes = bytes - lastCtrlBytes;
        long dDrops = drops - lastCtrlDrops;
        lastCtrlNs = now;
        lastCtrlSent = sent;
        lastCtrlBytes = bytes;
        lastCtrlDrops = drops;

        if (rotating || selecting) return;

        int fps = (int) Math.round(dSent / dt);
        int kbps = (int) Math.round(dBytes * 8.0 / 1000.0 / dt);
        LIVE_INFO = p.outW + "x" + p.outH + " · " + fps + "fps · " + kbps + "kbps · 丢帧 " + drops;
        liveDetail = p.dispW + "x" + p.dispH + " · " + p.outW + "x" + p.outH + " · " + fps + "fps · " + kbps + "kbps";
        liveState = (adaptiveEnabled && (curFps < targetFps || curBitrate < targetBitrate) ? "直播中(自适应)  " : "直播中  ")
                + p.outW + "x" + p.outH + "  " + fps + "fps  " + kbps + "kbps  " + (curBitrate / 1000) + "kbps上限";

        if (adaptiveEnabled) {
            long total = dSent + dDrops;
            double dropRate = total > 0 ? (double) dDrops / total : 0;
            if (dSent == 0 || dropRate > 0.08) {
                goodTicks = 0;
                applyDown(p);
            } else if (dropRate < 0.01) {
                goodTicks++;
                if (goodTicks >= 5 && dSent > 0 && (curFps < targetFps || curBitrate < targetBitrate)) {
                    goodTicks = 0;
                    applyUp(p);
                }
            }
        }

        notifyTick++;
        if (notifyTick % 3 == 0) {
            postState(liveState);
            notifyLive(liveDetail);
        }
    }

    private void applyDown(Pipeline p) {
        int newFps = curFps, newBit = curBitrate;
        if (curFps > 24) {
            newFps = 24;
        } else if (curBitrate > MIN_BITRATE) {
            newBit = Math.max(MIN_BITRATE, curBitrate * 3 / 4);
        } else if (curFps > 15) {
            newFps = Math.max(15, curFps - 5);
        } else {
            return;
        }
        applyAdaptive(p, newBit, newFps);
    }

    private void applyUp(Pipeline p) {
        int newFps = curFps, newBit = curBitrate;
        if (curFps < targetFps) {
            newFps = Math.min(targetFps, curFps + 6);
        } else if (curBitrate < targetBitrate) {
            newBit = Math.min(targetBitrate, curBitrate + (targetBitrate - curBitrate) / 3 + 50_000);
        } else {
            return;
        }
        applyAdaptive(p, newBit, newFps);
    }

    private void applyAdaptive(Pipeline p, int bit, int fps) {
        if (bit == curBitrate && fps == curFps) return;
        curBitrate = bit;
        curFps = fps;
        try {
            p.enc.setBitrate(bit);
            p.gl.setTargetFps(fps);
        } catch (Throwable ignore) {
        }
    }

    // ------------------------------------------------------------------ rotation / region change

    private void scheduleRotationCheck() {
        if (main == null) return;
        main.removeCallbacks(rotateCheck);
        main.postDelayed(rotateCheck, 120);
    }

    /** 主线程调用：对比当前捕获尺寸/方向与真实显示，有变化就重建采集侧并原地切换分辨率。 */
    private void checkRotation() {
        final Pipeline p;
        synchronized (lock) {
            if (!capturing || rotating || selecting || shuttingDown || pipe == null) return;
            p = pipe;
        }
        Display d = dm.getDisplay(Display.DEFAULT_DISPLAY);
        if (d == null) return;
        DisplayMetrics m = new DisplayMetrics();
        d.getRealMetrics(m);
        int w = m.widthPixels;
        int h = m.heightPixels;
        int rot = d.getRotation();
        if (w <= 0 || h <= 0) return;
        if (w == p.dispW && h == p.dispH && rot == p.rotation) return;
        float[] nr = rotateNorm(p.nL, p.nT, p.nR, p.nB, p.rotation, rot);
        startRebuild(p, w, h, m.densityDpi, rot, nr, "屏幕旋转，直播同步中…", " · 已随屏幕旋转");
    }

    /** U2：主线程调用，用新选区原地重建采集侧，复用 RTMP 连接。norm 为当前屏幕方向下的归一化坐标。 */
    private void changeRegionNorm(final float[] norm) {
        final Pipeline p;
        synchronized (lock) {
            if (!capturing || rotating || shuttingDown || pipe == null) {
                postState("未在直播");
                return;
            }
            p = pipe;
        }
        Display d = dm.getDisplay(Display.DEFAULT_DISPLAY);
        if (d == null) return;
        DisplayMetrics m = new DisplayMetrics();
        d.getRealMetrics(m);
        startRebuild(p, m.widthPixels, m.heightPixels, m.densityDpi, d.getRotation(), norm,
                "切换直播区域，同步中…", " · 已切换区域");
    }

    /**
     * 重建采集编码侧（旋转或换区共用）：停旧编码器 → 新尺寸编码器/渲染器 → 复用 VirtualDisplay
     * （resize + setSurface）→ 换 Pipeline。RTMP 连接与 WHEP 会话保持不变。
     */
    private void startRebuild(final Pipeline old, final int newW, final int newH,
                              final int newDpi, final int newRot, final float[] norm,
                              final String progressText, final String note) {
        final int myGen = currentGeneration();
        final RtmpPublisher pub;
        synchronized (lock) {
            if (rotating || shuttingDown || pipe != old || !capturing || publisher == null) return;
            rotating = true;
            pub = publisher;
        }
        postState(progressText);
        notifyLive(progressText);
        new Thread(() -> {
            H264Encoder enc = null;
            GlRenderer gl = null;
            boolean oldEncoderStopped = false;
            try {
                final int[] px = pixelRegion(norm, newW, newH);
                final int ew = px[2], eh = px[3];
                final Rect crop = new Rect(px[0], px[1], px[0] + ew, px[1] + eh);
                final int[] out = outSize(ew, eh, maxLongEdge);
                final float nL = clamp01(norm[0]), nT = clamp01(norm[1]), nR = clamp01(norm[2]), nB = clamp01(norm[3]);
                final int seq = nextSeq();
                final int useBit = curBitrate > 0 ? curBitrate : targetBitrate;
                final int useFps = Math.max(10, Math.min(60, curFps > 0 ? curFps : targetFps));

                // 1) 先停旧编码器（停止再产出旧分辨率帧；已入队的帧仍携带旧参数集，发布端按帧快照配置）
                try {
                    old.enc.stop();
                } catch (Throwable ignore) {
                }
                oldEncoderStopped = true;

                // 2) 新分辨率编码器（参数集变化会通过同一个 RtmpPublisher 发出新的 AVC 序列头 + 关键帧内嵌 SPS/PPS）
                final H264Encoder fenc = new H264Encoder(out[0], out[1], useBit, useFps, keyInterval,
                        new H264Encoder.Callback() {
                            @Override
                            public void onConfig(byte[] sps, byte[] pps) {
                                pub.setAvcConfig(NaluUtil.buildAvcConfig(sps, pps));
                            }

                            @Override
                            public void onFrame(byte[] data, long ptsUs, boolean key) {
                                pub.offer(new RtmpPublisher.Frame(data, ptsUs, key));
                            }

                            @Override
                            public void onError(String message) {
                                main.post(() -> onPipelineError(myGen, seq, "编码器错误: " + message));
                            }
                        });
                enc = fenc;
                fenc.start();

                final GlRenderer fgl = new GlRenderer(fenc.getInputSurface(), newW, newH, crop, out[0], out[1]);
                fgl.setTargetFps(useFps);
                gl = fgl;
                fgl.start();

                synchronized (lock) {
                    if (myGen != generation || shuttingDown || pipe != old) throw new IllegalStateException("已停止");
                }

                // 3) 复用同一个 VirtualDisplay：调整到新屏幕尺寸并接到新渲染器的 Surface
                VirtualDisplay vd = old.vd;
                vd.resize(newW, newH, newDpi);
                vd.setSurface(fgl.getInputSurface());

                final Pipeline np = new Pipeline(seq, vd, fgl, fenc,
                        newW, newH, newDpi, newRot, crop, out[0], out[1], nL, nT, nR, nB);
                synchronized (lock) {
                    if (myGen != generation || shuttingDown || pipe != old) throw new IllegalStateException("已停止");
                    pipe = np;
                    rotating = false;
                }
                // 新管线接管，本地引用置空
                enc = null;
                gl = null;

                prefs.saveRegion(new float[]{nL, nT, nR, nB}, newRot);

                // 4) 释放旧渲染器（旧编码器已停；VirtualDisplay 与 RTMP 连接保留）
                try {
                    old.gl.stop();
                } catch (Throwable ignore) {
                }

                resetCtrlStats();
                if (liveSinceMs == 0) {
                    liveSinceMs = System.currentTimeMillis();
                    LIVE_SINCE = liveSinceMs;
                }
                liveDetail = newW + "x" + newH + " · 区域 " + out[0] + "x" + out[1] + " · " + useFps + "fps";
                liveState = "直播中  " + out[0] + "x" + out[1] + "  " + useFps + "fps  " + (useBit / 1000) + "kbps" + note;
                LIVE_INFO = out[0] + "x" + out[1] + " · 切换中…";
                notifyLive(liveDetail);
                postState(liveState);
                // 旋转动画过程中屏幕尺寸可能还会变，再检查一次
                main.postDelayed(this::checkRotation, 100);
            } catch (Throwable t) {
                synchronized (lock) {
                    rotating = false;
                }
                safeRelease(null, gl, enc);
                final String m = msg(t);
                if (myGen == currentGeneration()) {
                    if (!oldEncoderStopped) {
                        main.post(() -> postState("重建失败: " + m));
                        return;
                    }
                    main.post(() -> {
                        if (myGen == currentGeneration()) {
                            shutdownAll("重建失败: " + m);
                        }
                    });
                }
            }
        }, "sl-rebuild").start();
    }

    /** 旧—新方向的选区换算。Surface.ROTATION_x 是画面相对自然方向的旋转。 */
    private static float[] rotateNorm(float l, float t, float r, float b, int fromRot, int toRot) {
        int d = ((toRot - fromRot) % 4 + 4) % 4;
        switch (d) {
            case 1: // 90°：旧 (x,y) → 新 (y, 1-x)
                return new float[]{t, 1f - r, b, 1f - l};
            case 2: // 180°
                return new float[]{1f - r, 1f - b, 1f - l, 1f - t};
            case 3: // 270°：旧 (x,y) → 新 (1-y, x)
                return new float[]{1f - b, l, 1f - t, r};
            default:
                return new float[]{l, t, r, b};
        }
    }

    private static float[] normFromRect(Rect rect, int vw, int vh) {
        if (vw <= 0 || vh <= 0) return new float[]{0f, 0f, 1f, 1f};
        float l = clamp01(rect.left / (float) vw);
        float t = clamp01(rect.top / (float) vh);
        float r = clamp01(rect.right / (float) vw);
        float b = clamp01(rect.bottom / (float) vh);
        if (r - l < 0.01f) r = Math.min(1f, l + 0.01f);
        if (b - t < 0.01f) b = Math.min(1f, t + 0.01f);
        return new float[]{l, t, r, b};
    }

    /** 归一化选区 → 当前屏幕尺寸下的像素区域 [x, y, w, h]（w/h 偶数，至少 16）。 */
    private static int[] pixelRegion(float[] nr, int dispW, int dispH) {
        float l = clamp01(nr[0]);
        float t = clamp01(nr[1]);
        float r = clamp01(nr[2]);
        float b = clamp01(nr[3]);
        if (r - l < 0.002f) r = Math.min(1f, l + 0.002f);
        if (b - t < 0.002f) b = Math.min(1f, t + 0.002f);
        int x = Math.round(l * dispW);
        int y = Math.round(t * dispH);
        int w = Math.round((r - l) * dispW);
        int h = Math.round((b - t) * dispH);
        x = Math.max(0, Math.min(Math.max(0, dispW - 16), x));
        y = Math.max(0, Math.min(Math.max(0, dispH - 16), y));
        w = Math.max(16, Math.min(dispW - x, w));
        h = Math.max(16, Math.min(dispH - y, h));
        w = (w / 2) * 2;
        h = (h / 2) * 2;
        if (w < 16) w = Math.max(2, (dispW - x) & ~1);
        if (h < 16) h = Math.max(2, (dispH - y) & ~1);
        return new int[]{x, y, w, h};
    }

    /** A3：按长边上限等比缩放输出尺寸（偶数、至少 16）。maxLong <= 0 表示不限。 */
    private static int[] outSize(int w, int h, int maxLong) {
        int longEdge = Math.max(w, h);
        if (maxLong > 0 && longEdge > maxLong) {
            double s = maxLong / (double) longEdge;
            int nw = (int) Math.round(w * s);
            int nh = (int) Math.round(h * s);
            w = Math.max(16, nw & ~1);
            h = Math.max(16, nh & ~1);
        }
        w = Math.max(16, w & ~1);
        h = Math.max(16, h & ~1);
        return new int[]{w, h};
    }

    private static float clamp01(float v) {
        return v < 0f ? 0f : (v > 1f ? 1f : v);
    }

    // ------------------------------------------------------------------ teardown

    private void shutdownAll(String state) {
        synchronized (lock) {
            if (shuttingDown) return;
            shuttingDown = true;
            generation++;
            teardownPipelineLocked();
        }
        releaseProjectionAsync(state);
    }

    /** stop 之后调用也要能收尾（不依赖 shuttingDown 标记），保证投影一定释放。 */
    private void releaseProjectionAsync(final String state) {
        main.post(() -> {
            main.removeCallbacks(ctrlTick);
            main.removeCallbacks(rotateCheck);
            selecting = false;
            removeOverlay();
            live = false;
            LIVE = false;
            LIVE_INFO = "";
            LIVE_SINCE = 0;
            MediaProjection p = projection;
            projection = null;
            if (p != null) {
                try {
                    p.stop();
                } catch (Throwable ignore) {
                }
            }
            postState(state);
            try {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } catch (Throwable ignore) {
            }
            stopSelf();
        });
    }

    private void teardownPipelineLocked() {
        capturing = false;
        rotating = false;
        live = false;
        LIVE = false;
        LIVE_INFO = "";
        Pipeline p = pipe;
        pipe = null;
        RtmpPublisher pub = publisher;
        publisher = null;
        if (p != null) {
            safeRelease(p.vd, p.gl, p.enc);
        }
        if (pub != null) {
            try {
                pub.close();
            } catch (Throwable ignore) {
            }
        }
    }

    private static void safeRelease(VirtualDisplay vd, GlRenderer gl, H264Encoder enc) {
        if (vd != null) {
            try {
                vd.release();
            } catch (Throwable ignore) {
            }
        }
        if (gl != null) {
            try {
                gl.stop();
            } catch (Throwable ignore) {
            }
        }
        if (enc != null) {
            try {
                enc.stop();
            } catch (Throwable ignore) {
            }
        }
    }

    private static String msg(Throwable t) {
        return t == null ? "unknown" : (t.getMessage() == null ? t.toString() : t.getMessage());
    }

    @Override
    public void onDestroy() {
        removeOverlay();
        synchronized (lock) {
            shuttingDown = true;
            generation++;
            teardownPipelineLocked();
        }
        if (main != null) {
            main.removeCallbacks(ctrlTick);
            main.removeCallbacks(rotateCheck);
        }
        live = false;
        LIVE = false;
        LIVE_INFO = "";
        LIVE_SINCE = 0;
        if (projection != null) {
            try {
                projection.stop();
            } catch (Throwable ignore) {
            }
            projection = null;
        }
        super.onDestroy();
    }

    // ------------------------------------------------------------------ notification / state

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "ScreenLive 直播状态", NotificationManager.IMPORTANCE_DEFAULT);
            ch.setDescription("直播状态常驻通知：显示直播画面参数与时长，可直接停止");
            ch.setShowBadge(false);
            ch.enableVibration(false);
            ch.setSound(null, null);
            ch.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
            nm.createNotificationChannel(ch);
        }
    }

    private Notification buildNotification() {
        boolean isLive = live;
        String detail = liveDetail;
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) piFlags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, piFlags);

        Intent stop = new Intent(this, CaptureService.class).setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 1, stop, piFlags);

        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            b = new Notification.Builder(this, CHANNEL_ID);
        } else {
            b = new Notification.Builder(this);
        }
        String text = isLive ? ("直播中 · " + detail) : statusText;
        b.setSmallIcon(android.R.drawable.ic_menu_camera)
                .setContentTitle(isLive ? "ScreenLive 直播中" : "ScreenLive")
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(true)
                .setContentIntent(pi);
        try {
            if (isLive && liveSinceMs > 0) {
                b.setWhen(liveSinceMs);
                b.setUsesChronometer(true);
            }
            if (Build.VERSION.SDK_INT >= 26) {
                b.setColor(0xFF00B8D4);
                b.setColorized(isLive);
            }
            if (Build.VERSION.SDK_INT >= 31) {
                b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
            }
            b.addAction(new Notification.Action.Builder(
                    Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
                    "停止直播", stopPi).build());
        } catch (Throwable ignore) {
        }
        Notification n = b.build();
        if (isLive) {
            n.flags |= Notification.FLAG_ONGOING_EVENT | Notification.FLAG_NO_CLEAR;
        }
        return n;
    }

    private void startForegroundCompat(String text) {
        live = false;
        statusText = text;
        Notification n = buildNotification();
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
            } else {
                startForeground(NOTIF_ID, n);
            }
        } catch (Throwable t) {
            postState("前台服务启动失败: " + msg(t));
        }
    }

    /** 非直播阶段的普通状态提示（准备、框选、连接中）。 */
    private void notifyStatus(String text) {
        statusText = text;
        if (live) return;
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            nm.notify(NOTIF_ID, buildNotification());
        } catch (Throwable ignore) {
        }
    }

    /** 直播中状态：状态栏常驻通知显示分辨率/区域/帧率/时长。 */
    private void notifyLive(String detail) {
        live = true;
        liveDetail = detail;
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            nm.notify(NOTIF_ID, buildNotification());
        } catch (Throwable ignore) {
        }
    }

    private void postState(String state) {
        LAST_STATE = state;
        try {
            Intent i = new Intent(ACTION_STATE);
            i.setPackage(getPackageName());
            i.putExtra(EXTRA_STATE, state);
            sendBroadcast(i);
        } catch (Throwable ignore) {
        }
    }
}
