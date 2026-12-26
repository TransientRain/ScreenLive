package com.screenlive.app;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputType;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.Locale;

/**
 * 主界面：开始（框选区域直播）/ 更换区域（直播中不中断）/ 停止 / 设置（预设、码率、帧率、分辨率上限）
 * / 分享观看链接与外置密钥。纯原生 Activity，无第三方依赖。
 */
public final class MainActivity extends Activity {
    private static final int REQ_CAPTURE = 100;
    private static final int REQ_NOTIF = 101;

    private AppPrefs prefs;

    private TextView statusView;
    private TextView liveView;
    private TextView tokenView;
    private TextView publishView;
    private TextView viewerView;
    private Button btnStart, btnStop, btnChange, btnRegen;
    private final Button[] presetBtns = new Button[3];
    private EditText etHost, etBitrate, etFps, etEdge;
    private CheckBox cbAdaptive;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private final Runnable poll = new Runnable() {
        @Override
        public void run() {
            refreshLiveUi();
            ui.postDelayed(this, 500);
        }
    };

    private final BroadcastReceiver stateReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String s = intent.getStringExtra(CaptureService.EXTRA_STATE);
            if (s != null && statusView != null) statusView.setText(s);
        }
    };

    private int dp(int v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }

    private Button mkButton(String text, int bg, int fg, int heightDp, boolean bold) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(15);
        b.setTextColor(fg);
        if (bold) b.setTypeface(Typeface.DEFAULT_BOLD);
        GradientDrawable g = new GradientDrawable();
        g.setColor(bg);
        g.setCornerRadius(dp(12));
        b.setBackground(g);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(heightDp));
        lp.topMargin = dp(10);
        b.setLayoutParams(lp);
        return b;
    }

    private LinearLayout mkCard() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF16202A);
        bg.setCornerRadius(dp(12));
        box.setBackground(bg);
        box.setPadding(dp(16), dp(14), dp(16), dp(14));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(14);
        box.setLayoutParams(lp);
        return box;
    }

    private TextView mkLabel(String text, int color, int sp) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextColor(color);
        t.setTextSize(sp);
        return t;
    }

    private String fmtDuration(long ms) {
        if (ms < 0) ms = 0;
        long s = ms / 1000;
        long h = s / 3600, m = (s % 3600) / 60, sec = s % 60;
        if (h > 0) return String.format(Locale.US, "%d:%02d:%02d", h, m, sec);
        return String.format(Locale.US, "%02d:%02d", m, sec);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = AppPrefs.get(this);

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(0xFF0E1318);

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(22), dp(36), dp(22), dp(28));
        scroll.addView(content);

        TextView title = new TextView(this);
        title.setText("ScreenLive");
        title.setTextColor(Color.WHITE);
        title.setTextSize(28);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        content.addView(title);

        TextView sub = new TextView(this);
        sub.setText("屏幕区域直播 · 延迟优先 · 纯视频");
        sub.setTextColor(0xFF8FA3B0);
        sub.setTextSize(14);
        sub.setPadding(0, dp(4), 0, dp(6));
        content.addView(sub);

        // ---------------- 状态卡片（U3） ----------------
        LinearLayout statusBox = mkCard();
        statusBox.addView(mkLabel("当前状态", 0xFF8FA3B0, 12));
        statusView = mkLabel(CaptureService.LAST_STATE == null ? "未开始" : CaptureService.LAST_STATE, 0xFF00E5FF, 17);
        statusView.setTypeface(Typeface.DEFAULT_BOLD);
        statusView.setPadding(0, dp(4), 0, 0);
        statusBox.addView(statusView);
        liveView = mkLabel("未直播", 0xFFB8C7D2, 13);
        liveView.setPadding(0, dp(6), 0, 0);
        liveView.setTypeface(Typeface.MONOSPACE);
        statusBox.addView(liveView);
        content.addView(statusBox);

        // ---------------- 操作按钮 ----------------
        btnStart = mkButton("开始直播（框选区域）", 0xFF00B8D4, 0xFF00161B, 52, true);
        btnStart.setOnClickListener(v -> onStartClicked());
        content.addView(btnStart);

        btnChange = mkButton("更换直播区域（不中断直播）", 0xFF16323A, 0xFF7FE7F5, 48, false);
        btnChange.setOnClickListener(v -> onChangeRegionClicked());
        content.addView(btnChange);

        btnStop = mkButton("停止直播", 0xFF3A1F24, 0xFFFF6E6E, 48, true);
        btnStop.setOnClickListener(v -> {
            Intent i = new Intent(this, CaptureService.class).setAction(CaptureService.ACTION_STOP);
            startService(i);
            statusView.setText("正在停止…");
        });
        content.addView(btnStop);

        Button btnHide = mkButton("隐藏界面（后台继续推流）", 0xFF1E2A35, 0xFFD5DEE5, 44, false);
        btnHide.setOnClickListener(v -> moveTaskToBack(true));
        content.addView(btnHide);

        // ---------------- 推流 / 观看链接（U4 + S2） ----------------
        LinearLayout linkBox = mkCard();
        linkBox.addView(mkLabel("推流与观看（流名 = 随机密钥，不知道地址无法观看也无法顶替推流）", 0xFF8FA3B0, 12));
        tokenView = mkLabel("", 0xFFFFC857, 14);
        tokenView.setTypeface(Typeface.MONOSPACE);
        tokenView.setPadding(0, dp(6), 0, 0);
        tokenView.setTextIsSelectable(true);
        linkBox.addView(tokenView);
        publishView = mkLabel("", 0xFFB8C7D2, 12);
        publishView.setTypeface(Typeface.MONOSPACE);
        publishView.setPadding(0, dp(6), 0, 0);
        publishView.setTextIsSelectable(true);
        linkBox.addView(publishView);
        viewerView = mkLabel("", 0xFF7FE7F5, 12);
        viewerView.setTypeface(Typeface.MONOSPACE);
        viewerView.setPadding(0, dp(4), 0, 0);
        viewerView.setTextIsSelectable(true);
        linkBox.addView(viewerView);
        TextView lowLatencyHint = mkLabel("观看：电脑或手机浏览器直接打开上面的观看链接即可（MediaMTX 内置 WHEP 页，纯视频、无需安装插件）", 0xFF8FA3B0, 11);
        lowLatencyHint.setPadding(0, dp(6), 0, 0);
        linkBox.addView(lowLatencyHint);

        // 两行小按钮：复制 / 重新生成
        LinearLayout copyRow1 = new LinearLayout(this);
        copyRow1.setOrientation(LinearLayout.HORIZONTAL);
        Button btnCopyViewer = mkSmallButton("复制观看链接", 0xFF1E3A42, 0xFF9FEAF5);
        btnCopyViewer.setOnClickListener(v -> copyText("观看链接", prefs.viewerUrl()));
        Button btnCopyPub = mkSmallButton("复制推流地址", 0xFF232D38, 0xFFC9D6E0);
        btnCopyPub.setOnClickListener(v -> copyText("推流地址", prefs.publishUrl()));
        copyRow1.addView(btnCopyViewer);
        copyRow1.addView(btnCopyPub);
        linkBox.addView(copyRow1);

        LinearLayout copyRow2 = new LinearLayout(this);
        copyRow2.setOrientation(LinearLayout.HORIZONTAL);
        btnRegen = mkSmallButton("重新生成密钥", 0xFF3A2A1A, 0xFFFFC857);
        btnRegen.setOnClickListener(v -> onRegenerateClicked());
        copyRow2.addView(btnRegen);
        linkBox.addView(copyRow2);
        content.addView(linkBox);

        // ---------------- 画质预设（A6） ----------------
        LinearLayout presetBox = mkCard();
        presetBox.addView(mkLabel("画质预设（下一场直播生效）", 0xFF8FA3B0, 12));
        LinearLayout presetRow = new LinearLayout(this);
        presetRow.setOrientation(LinearLayout.HORIZONTAL);
        presetRow.setPadding(0, dp(8), 0, 0);
        for (int i = 0; i < 3; i++) {
            final int idx = i;
            Button b = new Button(this);
            b.setAllCaps(false);
            b.setTextSize(14);
            b.setText(AppPrefs.presetName(i) + "\n" + (AppPrefs.presetValues(i)[0] / 1000) + "k/" + AppPrefs.presetValues(i)[1] + "fps");
            b.setOnClickListener(v -> {
                prefs.applyPreset(idx);
                syncSettingsUi();
                Toast.makeText(this, "已选择预设：" + AppPrefs.presetName(idx), Toast.LENGTH_SHORT).show();
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(56), 1f);
            lp.setMargins(dp(3), 0, dp(3), 0);
            b.setLayoutParams(lp);
            presetRow.addView(b);
            presetBtns[i] = b;
        }
        presetBox.addView(presetRow);
        content.addView(presetBox);

        // ---------------- 高级设置（A6） ----------------
        LinearLayout advBox = mkCard();
        advBox.addView(mkLabel("高级设置（下一场直播生效）", 0xFF8FA3B0, 12));
        etHost = mkEdit("服务器地址：公网 IP 或域名（必填，如 live.example.com）", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        etBitrate = mkEdit("码率 kbps", InputType.TYPE_CLASS_NUMBER);
        etFps = mkEdit("帧率 fps (10-60)", InputType.TYPE_CLASS_NUMBER);
        etEdge = mkEdit("输出长边上限 px（0=不限，默认 1440）", InputType.TYPE_CLASS_NUMBER);
        advBox.addView(etHost);
        advBox.addView(etBitrate);
        advBox.addView(etFps);
        advBox.addView(etEdge);
        cbAdaptive = new CheckBox(this);
        cbAdaptive.setText("网络拥塞时自动降低码率/帧率，恢复后自动升回");
        cbAdaptive.setTextColor(0xFFB8C7D2);
        cbAdaptive.setTextSize(13);
        cbAdaptive.setPadding(0, dp(8), 0, 0);
        advBox.addView(cbAdaptive);
        Button btnSave = mkButton("保存设置", 0xFF0E5A6B, 0xFFE6FBFF, 46, true);
        btnSave.setOnClickListener(v -> onSaveSettings());
        advBox.addView(btnSave);
        content.addView(advBox);

        // ---------------- 说明（U6） ----------------
        TextView help = new TextView(this);
        help.setText("用法：点「开始直播」→ 允许录屏 → 全屏框选界面拖出要直播的矩形，松手即推流。\n\n" +
                "• 上次的选区会被记住：下次开始可直接点「沿用上次区域」一键开播，也可重新拖动\n" +
                "• 直播中点「更换直播区域」可重新框选，不中断直播、网页不重连\n" +
                "• 屏幕旋转（横竖屏/倒置）时直播不停止、网页不重连，选区随画面内容一起转\n" +
                "• 只有「停止直播」/ 通知栏「停止直播」/ 系统收回录屏授权才会结束直播\n" +
                "• 通知栏常驻直播状态；本页状态卡片实时显示 分辨率·帧率·码率·丢帧·时长\n" +
                "• 直播时手机需保持亮屏解锁；可切到其他应用或隐藏本界面\n" +
                "• 观看：用电脑或手机浏览器直接打开上方「观看」链接即可，无需进入本 App，也无需安装任何插件");
        help.setTextColor(0xFF9FB2C0);
        help.setTextSize(13);
        help.setLineSpacing(dp(3), 1f);
        help.setPadding(0, dp(22), 0, 0);
        content.addView(help);

        if (!Settings.canDrawOverlays(this)) {
            TextView warn = new TextView(this);
            warn.setText("首次使用需授权「显示在其他应用上层」（用于框选区域），点开始后按系统提示开启即可。");
            warn.setTextColor(0xFFFFC857);
            warn.setTextSize(13);
            warn.setPadding(0, dp(16), 0, 0);
            content.addView(warn);
        }

        setContentView(scroll);
        syncSettingsUi();
        refreshLiveUi();
    }

    private Button mkSmallButton(String text, int bg, int fg) {
        Button b = new Button(this);
        b.setAllCaps(false);
        b.setText(text);
        b.setTextSize(13);
        b.setTextColor(fg);
        GradientDrawable g = new GradientDrawable();
        g.setColor(bg);
        g.setCornerRadius(dp(10));
        b.setBackground(g);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(40), 1f);
        lp.setMargins(dp(3), dp(8), dp(3), 0);
        b.setLayoutParams(lp);
        return b;
    }

    private EditText mkEdit(String hint, int inputType) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setHintTextColor(0xFF6C7F8C);
        e.setTextColor(Color.WHITE);
        e.setTextSize(14);
        e.setInputType(inputType);
        e.setSingleLine(true);
        GradientDrawable g = new GradientDrawable();
        g.setColor(0xFF0E1A22);
        g.setCornerRadius(dp(8));
        e.setBackground(g);
        e.setPadding(dp(12), dp(8), dp(12), dp(8));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(8);
        e.setLayoutParams(lp);
        return e;
    }

    private void syncSettingsUi() {
        tokenView.setText("流名密钥  " + prefs.token());
        publishView.setText(prefs.hasHost() ? "推流  " + prefs.publishUrl() : "推流  （未配置服务器地址，请在下方「高级设置」填写并保存）");
        viewerView.setText(prefs.hasHost() ? "观看  " + prefs.viewerUrl() : "观看  （未配置服务器地址）");
        etHost.setText(prefs.host());
        etBitrate.setText(String.valueOf(prefs.bitrate() / 1000));
        etFps.setText(String.valueOf(prefs.fps()));
        etEdge.setText(String.valueOf(prefs.maxEdge()));
        cbAdaptive.setChecked(prefs.adaptive());
        for (int i = 0; i < 3; i++) {
            boolean sel = prefs.matchesPreset(i);
            presetBtns[i].setTextColor(sel ? 0xFF00161B : 0xFFD5DEE5);
            GradientDrawable g = new GradientDrawable();
            g.setColor(sel ? 0xFF00B8D4 : 0xFF1E2A35);
            g.setCornerRadius(dp(10));
            presetBtns[i].setBackground(g);
        }
    }

    private void refreshLiveUi() {
        boolean live = CaptureService.LIVE;
        if (live) {
            long since = CaptureService.LIVE_SINCE;
            long dur = since > 0 ? System.currentTimeMillis() - since : 0;
            liveView.setText("直播中 · " + CaptureService.LIVE_INFO + "\n已推流 " + fmtDuration(dur));
            liveView.setTextColor(0xFF00E5A0);
        } else {
            liveView.setText("未直播");
            liveView.setTextColor(0xFF7C8B97);
        }
        setEnabledAlpha(btnStop, live);
        setEnabledAlpha(btnChange, live);
        setEnabledAlpha(btnRegen, !live);
    }

    private void setEnabledAlpha(View v, boolean on) {
        v.setEnabled(on);
        v.setAlpha(on ? 1f : 0.4f);
    }

    private void copyText(String label, String text) {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText(label, text));
            Toast.makeText(this, "已复制：" + text, Toast.LENGTH_LONG).show();
        } catch (Throwable t) {
            Toast.makeText(this, "复制失败: " + t.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void onRegenerateClicked() {
        if (CaptureService.LIVE) {
            Toast.makeText(this, "直播中不能重新生成，请先停止直播", Toast.LENGTH_SHORT).show();
            return;
        }
        prefs.setToken(prefs.newToken());
        syncSettingsUi();
        Toast.makeText(this, "已生成新密钥，旧的观看链接和推流地址已失效", Toast.LENGTH_LONG).show();
    }

    private void onSaveSettings() {
        String host = etHost.getText().toString().trim();
        host = host.replaceFirst("^(?i)(rtmp|http|https)://", "").replaceAll("/+$", "").trim();
        if (host.isEmpty() || !host.matches("[A-Za-z0-9][A-Za-z0-9.-]*")) {
            Toast.makeText(this, "请填写正确的服务器地址（公网 IP 或域名，不含端口和协议）", Toast.LENGTH_LONG).show();
            return;
        }
        int bitKbps, fps, edge;
        try {
            bitKbps = Integer.parseInt(etBitrate.getText().toString().trim());
            fps = Integer.parseInt(etFps.getText().toString().trim());
            edge = Integer.parseInt(etEdge.getText().toString().trim());
        } catch (Throwable t) {
            Toast.makeText(this, "请输入数字", Toast.LENGTH_SHORT).show();
            return;
        }
        if (bitKbps < 300 || bitKbps > 12000) {
            Toast.makeText(this, "码率范围 300 ~ 12000 kbps", Toast.LENGTH_SHORT).show();
            return;
        }
        if (fps < 10 || fps > 60) {
            Toast.makeText(this, "帧率范围 10 ~ 60", Toast.LENGTH_SHORT).show();
            return;
        }
        if (edge != 0 && (edge < 360 || edge > 4096)) {
            Toast.makeText(this, "长边上限 0 或 360 ~ 4096", Toast.LENGTH_SHORT).show();
            return;
        }
        prefs.setHost(host);
        prefs.saveAdvanced(bitKbps * 1000, fps, prefs.gop(), edge, cbAdaptive.isChecked());
        syncSettingsUi();
        Toast.makeText(this, CaptureService.LIVE ? "已保存，停止后重新开始直播生效" : "已保存", Toast.LENGTH_SHORT).show();
    }

    private void onChangeRegionClicked() {
        if (!CaptureService.LIVE) {
            Toast.makeText(this, "当前未在直播", Toast.LENGTH_SHORT).show();
            return;
        }
        // 先把本界面退到后台，让下层应用（游戏等）露出来，再弹出框选层
        moveTaskToBack(true);
        Intent i = new Intent(this, CaptureService.class).setAction(CaptureService.ACTION_CHANGE_REGION);
        startService(i);
    }

    // ------------------------------------------------------------------ start flow

    private void onStartClicked() {
        if (!prefs.hasHost()) {
            Toast.makeText(this, "请先在下方「高级设置」填写服务器地址并保存", Toast.LENGTH_LONG).show();
            return;
        }
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "请先允许「显示在其他应用上层」，返回后再点开始", Toast.LENGTH_LONG).show();
            try {
                Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName()));
                startActivity(i);
            } catch (Throwable t) {
                try {
                    startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION));
                } catch (Throwable ignore) {
                }
            }
            return;
        }
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                if (checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, REQ_NOTIF);
                    return; // 结果回来后再弹录屏授权
                }
            } catch (Throwable ignore) {
            }
        }
        launchCaptureConsent();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_NOTIF) {
            launchCaptureConsent();
        }
    }

    private void launchCaptureConsent() {
        try {
            MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
            startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE);
        } catch (Throwable t) {
            Toast.makeText(this, "无法请求录屏权限: " + t.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_CAPTURE) return;
        if (resultCode == RESULT_OK && data != null) {
            Intent svc = new Intent(this, CaptureService.class)
                    .setAction(CaptureService.ACTION_START)
                    .putExtra(CaptureService.EXTRA_RESULT_CODE, resultCode)
                    .putExtra(CaptureService.EXTRA_RESULT_DATA, data);
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(svc);
                } else {
                    startService(svc);
                }
                statusView.setText("准备框选区域…");
            } catch (Throwable t) {
                statusView.setText("启动服务失败: " + t.getMessage());
            }
        } else {
            statusView.setText("已取消录屏授权");
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        IntentFilter f = new IntentFilter(CaptureService.ACTION_STATE);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(stateReceiver, f, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(stateReceiver, f);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (statusView != null) {
            String last = CaptureService.LAST_STATE;
            statusView.setText(last == null ? "未开始" : last);
        }
        if (prefs != null) syncSettingsUi();
        ui.removeCallbacks(poll);
        ui.postDelayed(poll, 200);
    }

    @Override
    protected void onPause() {
        ui.removeCallbacks(poll);
        super.onPause();
    }

    @Override
    protected void onStop() {
        try {
            unregisterReceiver(stateReceiver);
        } catch (Throwable ignore) {
        }
        super.onStop();
    }
}
