package com.screenlive.app;

/** 默认推流参数（实际运行值来自 App 设置页 AppPrefs，这里仅作默认值与说明）。 */
public final class StreamConfig {
    public static final String HOST = AppPrefs.DEFAULT_HOST;
    public static final int PORT = AppPrefs.DEFAULT_PORT;
    public static final String APP = AppPrefs.DEFAULT_APP;
    /** 旧版固定流名；App 现在默认使用 AppPrefs 里生成的随机密钥作为流名。 */
    public static final String STREAM_KEY = "screen";

    /** 视频码率（CBR 硬上限，延迟优先默认 2Mbps，避免上行排队） */
    public static final int BITRATE = AppPrefs.DEFAULT_BITRATE;
    /** 输出帧率 */
    public static final int FPS = AppPrefs.DEFAULT_FPS;
    /** 关键帧间隔（秒） */
    public static final int KEY_INTERVAL_SEC = AppPrefs.DEFAULT_GOP;
    /** 输出长边上限（像素），超出等比缩小 */
    public static final int MAX_LONG_EDGE = AppPrefs.DEFAULT_MAX_EDGE;

    private StreamConfig() {}
}
