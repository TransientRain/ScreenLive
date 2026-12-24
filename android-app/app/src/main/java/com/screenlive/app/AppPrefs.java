package com.screenlive.app;

import android.content.Context;
import android.content.SharedPreferences;

import java.security.SecureRandom;
import java.util.Locale;

/**
 * 应用设置持久化（A6 可配置参数 + S2 随机推流密钥 + U1 记住上次选区）。
 * 首次运行自动生成 16 位十六进制随机推流密钥（k 开头），作为 RTMP 流名使用：
 * 不知道密钥的人既看不到画面，也无法向同一路径推流顶替。
 */
public final class AppPrefs {
    /** 服务器地址（公网 IP 或域名）不写死，由用户在 App 高级设置里填写并保存在本机。 */
    public static final String DEFAULT_HOST = "";
    public static final int DEFAULT_PORT = 1935;
    public static final int DEFAULT_VIEW_PORT = 8889;
    public static final String DEFAULT_APP = "live";
    public static final int DEFAULT_BITRATE = 2_000_000;
    public static final int DEFAULT_FPS = 30;
    public static final int DEFAULT_GOP = 1;
    public static final int DEFAULT_MAX_EDGE = 1440;

    /** 预设：0 流畅 / 1 标准 / 2 高清：[码率 bps, 帧率, GOP 秒, 长边上限] */
    private static final int[][] PRESETS = {
            {1_200_000, 24, 1, 1280},
            {2_000_000, 30, 1, 1440},
            {4_000_000, 30, 1, 1920},
    };
    private static final String[] PRESET_NAMES = {"流畅", "标准", "高清"};

    private static volatile AppPrefs instance;

    private final SharedPreferences sp;

    private AppPrefs(Context c) {
        sp = c.getApplicationContext().getSharedPreferences("screenlive", Context.MODE_PRIVATE);
        if (!sp.contains("token") || sp.getString("token", "").isEmpty()) {
            sp.edit().putString("token", newToken()).apply();
        }
    }

    public static AppPrefs get(Context c) {
        AppPrefs p = instance;
        if (p == null) {
            synchronized (AppPrefs.class) {
                p = instance;
                if (p == null) {
                    p = new AppPrefs(c);
                    instance = p;
                }
            }
        }
        return p;
    }

    public String newToken() {
        byte[] b = new byte[8];
        new SecureRandom().nextBytes(b);
        StringBuilder sb = new StringBuilder("k");
        for (byte x : b) sb.append(String.format(Locale.US, "%02x", x & 0xFF));
        return sb.toString();
    }

    // ---------------- 基础参数 ----------------

    public String host() {
        String h = sp.getString("host", DEFAULT_HOST);
        return h == null ? "" : h.trim();
    }
    public void setHost(String h) {
        sp.edit().putString("host", h == null ? "" : h.trim()).apply();
    }
    public boolean hasHost() { return !host().isEmpty(); }
    public int port() { return sp.getInt("port", DEFAULT_PORT); }
    public String app() { return sp.getString("app", DEFAULT_APP); }
    public String token() {
        String t = sp.getString("token", "screen");
        return (t == null || t.isEmpty()) ? "screen" : t;
    }
    public void setToken(String t) { sp.edit().putString("token", t).apply(); }

    public int bitrate() { return sp.getInt("bitrate", DEFAULT_BITRATE); }
    public int fps() { return sp.getInt("fps", DEFAULT_FPS); }
    public int gop() { return sp.getInt("gop", DEFAULT_GOP); }
    public int maxEdge() { return sp.getInt("maxedge", DEFAULT_MAX_EDGE); }
    public boolean adaptive() { return sp.getBoolean("adaptive", true); }

    public void saveAdvanced(int bitrate, int fps, int gop, int maxEdge, boolean adaptive) {
        sp.edit()
                .putInt("bitrate", Math.max(300_000, Math.min(12_000_000, bitrate)))
                .putInt("fps", Math.max(10, Math.min(60, fps)))
                .putInt("gop", Math.max(1, Math.min(5, gop)))
                .putInt("maxedge", maxEdge <= 0 ? 0 : Math.max(360, Math.min(4096, maxEdge)))
                .putBoolean("adaptive", adaptive)
                .apply();
    }

    public int preset() { return sp.getInt("preset", 1); }
    public boolean matchesPreset(int idx) {
        int[] p = PRESETS[idx];
        return bitrate() == p[0] && fps() == p[1] && gop() == p[2] && maxEdge() == p[3];
    }
    public void applyPreset(int idx) {
        int[] p = PRESETS[idx];
        sp.edit()
                .putInt("preset", idx)
                .putInt("bitrate", p[0])
                .putInt("fps", p[1])
                .putInt("gop", p[2])
                .putInt("maxedge", p[3])
                .apply();
    }
    public static String presetName(int idx) { return PRESET_NAMES[Math.max(0, Math.min(2, idx))]; }
    public static int[] presetValues(int idx) { return PRESETS[Math.max(0, Math.min(2, idx))]; }

    // ---------------- 链接 ----------------

    public String publishUrl() {
        if (!hasHost()) return "";
        return "rtmp://" + host() + ":" + port() + "/" + app() + "/" + token();
    }

    /** 观看地址：MediaMTX 内置 WHEP 页，浏览器直接打开即可。 */
    public String viewerUrl() {
        if (!hasHost()) return "";
        return "http://" + host() + ":" + DEFAULT_VIEW_PORT + "/" + app() + "/" + token();
    }

    // ---------------- 上次选区（U1） ----------------

    public boolean hasRegion() { return sp.getBoolean("reg_has", false); }

    public void saveRegion(float[] n, int rotation) {
        sp.edit()
                .putBoolean("reg_has", true)
                .putFloat("reg_l", n[0]).putFloat("reg_t", n[1])
                .putFloat("reg_r", n[2]).putFloat("reg_b", n[3])
                .putInt("reg_rot", rotation)
                .apply();
    }

    /** 返回保存的归一化选区（当时方向）+ 当时 rotation；没有则 null。 */
    public float[] lastRegionNorm() {
        if (!hasRegion()) return null;
        return new float[]{
                sp.getFloat("reg_l", 0f), sp.getFloat("reg_t", 0f),
                sp.getFloat("reg_r", 1f), sp.getFloat("reg_b", 1f)
        };
    }

    public int lastRegionRotation() { return sp.getInt("reg_rot", 0); }
}
