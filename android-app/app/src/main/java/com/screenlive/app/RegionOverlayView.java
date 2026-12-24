package com.screenlive.app;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.View;

import java.util.Locale;

/**
 * 全屏半透明悬浮框选视图：拖一个矩形，松手即选定直播区域。
 * 若传入上次的归一化选区（U1），会在画面上预先画出上次区域，并在顶部提供「沿用上次区域」按钮。
 */
public final class RegionOverlayView extends View {
    public interface Listener {
        /** rect 为视图内像素坐标，vw/vh 为视图宽高（等于整屏尺寸），用于换算归一化坐标。 */
        void onRegion(Rect rect, int vw, int vh);
        void onReuse();
        void onCancel();
    }

    private final Listener listener;
    private final float d;
    private final Paint dimPaint = new Paint();
    private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint guidePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint prevPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint prevFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint sizeBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF cancelRect = new RectF();
    private final RectF reuseRect = new RectF();
    private final RectF sel = new RectF();
    private final RectF prevSel = new RectF();
    private final boolean hasPrev;
    private final float[] prevNormCopy;
    private final String reuseLabel;
    private final String hint;

    private float downX, downY, curX, curY;
    private boolean dragging;
    private boolean hasSel;
    private boolean finished;

    /**
     * @param prevNorm   上次归一化选区 [l,t,r,b]（当前屏幕方向下），没有传 null
     * @param reuseLabel 沿用按钮文案，如「沿用上次区域 720x540」
     * @param hint       顶部提示
     */
    public RegionOverlayView(Context ctx, Listener listener, float[] prevNorm, String reuseLabel, String hint) {
        super(ctx);
        this.listener = listener;
        this.reuseLabel = reuseLabel;
        this.hint = hint;
        this.hasPrev = prevNorm != null && prevNorm.length == 4;
        this.prevNormCopy = hasPrev ? new float[]{prevNorm[0], prevNorm[1], prevNorm[2], prevNorm[3]} : null;
        this.d = ctx.getResources().getDisplayMetrics().density;
        dimPaint.setColor(0xA0000000);

        borderPaint.setColor(0xFF00E5FF);
        borderPaint.setStyle(Paint.Style.STROKE);
        borderPaint.setStrokeWidth(2.5f * d);

        guidePaint.setColor(0xFF00E5FF);
        guidePaint.setStyle(Paint.Style.FILL);

        prevPaint.setColor(0xFFFFC857);
        prevPaint.setStyle(Paint.Style.STROKE);
        prevPaint.setStrokeWidth(2f * d);
        prevPaint.setPathEffect(new DashPathEffect(new float[]{8 * d, 6 * d}, 0));
        prevFill.setColor(0x22FFC857);
        prevFill.setStyle(Paint.Style.FILL);

        textPaint.setColor(Color.WHITE);
        textPaint.setTextSize(15f * d);
        textPaint.setTextAlign(Paint.Align.CENTER);

        textBgPaint.setColor(0xCC101418);
        sizeBgPaint.setColor(0xCC101418);

        setBackgroundColor(Color.TRANSPARENT);
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        float bw = 96f * d, bh = 40f * d;
        cancelRect.set((w - bw) / 2f, 46f * d, (w + bw) / 2f, 46f * d + bh);
        if (hasPrev) {
            float rw = Math.min(w - 32 * d, Math.max(180 * d, textPaint.measureText(reuseLabel) + 40 * d));
            float ry = 94f * d;
            reuseRect.set((w - rw) / 2f, ry, (w + rw) / 2f, ry + bh);
            prevSel.set(prevNormCopy[0] * w, prevNormCopy[1] * h, prevNormCopy[2] * w, prevNormCopy[3] * h);
        }
    }

    private void updateSel() {
        float l = Math.min(downX, curX), r = Math.max(downX, curX);
        float t = Math.min(downY, curY), b = Math.max(downY, curY);
        float maxW = getWidth(), maxH = getHeight();
        sel.set(Math.max(0, l), Math.max(0, t), Math.min(maxW, r), Math.min(maxH, b));
        hasSel = sel.width() >= 4 && sel.height() >= 4;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth(), h = getHeight();
        canvas.drawRect(0, 0, w, h, dimPaint);

        // 上次区域预览（U1）
        if (hasPrev && !hasSel) {
            canvas.drawRect(prevSel, prevFill);
            canvas.drawRect(prevSel, prevPaint);
            String ps = String.format(Locale.US, "上次 %dx%d", Math.round(prevSel.width()), Math.round(prevSel.height()));
            float pw = textPaint.measureText(ps);
            float px = Math.max(prevSel.left, 8 * d) + pw / 2 + 8 * d;
            float py = Math.max(prevSel.top, 150 * d);
            canvas.drawRoundRect(new RectF(px - pw / 2 - 8 * d, py - 14 * d, px + pw / 2 + 8 * d, py + 10 * d), 6 * d, 6 * d, sizeBgPaint);
            canvas.drawText(ps, px, py + 2 * d, textPaint);
        }

        // 选中区域外画半透明遮罩（中间保持全透明能看到底下的游戏/应用）
        if (hasSel) {
            canvas.drawRect(0, 0, w, sel.top, dimPaint);
            canvas.drawRect(0, sel.bottom, w, h, dimPaint);
            canvas.drawRect(0, sel.top, sel.left, sel.bottom, dimPaint);
            canvas.drawRect(sel.right, sel.top, w, sel.bottom, dimPaint);
            canvas.drawRect(sel, borderPaint);
            // 四角把手
            float c = 6f * d;
            canvas.drawRect(sel.left - c / 2, sel.top - c / 2, sel.left + c / 2, sel.top + c / 2, guidePaint);
            canvas.drawRect(sel.right - c / 2, sel.top - c / 2, sel.right + c / 2, sel.top + c / 2, guidePaint);
            canvas.drawRect(sel.left - c / 2, sel.bottom - c / 2, sel.left + c / 2, sel.bottom + c / 2, guidePaint);
            canvas.drawRect(sel.right - c / 2, sel.bottom - c / 2, sel.right + c / 2, sel.bottom + c / 2, guidePaint);
            // 尺寸提示
            String size = String.format(Locale.US, "%dx%d", Math.round(sel.width()), Math.round(sel.height()));
            float tw = textPaint.measureText(size);
            float tx = Math.max(sel.left, 8 * d) + tw / 2 + 8 * d;
            float ty = Math.max(sel.top, 150 * d);
            canvas.drawRoundRect(new RectF(tx - tw / 2 - 8 * d, ty - 14 * d, tx + tw / 2 + 8 * d, ty + 10 * d), 6 * d, 6 * d, sizeBgPaint);
            canvas.drawText(size, tx, ty + 2 * d, textPaint);
        }

        // 顶部提示
        String htext = dragging ? "松手即开始直播该区域" : hint;
        float hw = textPaint.measureText(htext);
        float hy = 28f * d;
        canvas.drawRoundRect(new RectF(w / 2f - hw / 2 - 14 * d, hy - 16 * d, w / 2f + hw / 2 + 14 * d, hy + 12 * d), 10 * d, 10 * d, textBgPaint);
        canvas.drawText(htext, w / 2f, hy + 2 * d, textPaint);

        // 取消按钮
        canvas.drawRoundRect(cancelRect, 10 * d, 10 * d, textBgPaint);
        Paint cancelText = new Paint(textPaint);
        cancelText.setColor(0xFFFF6E6E);
        canvas.drawText("取消", cancelRect.centerX(), cancelRect.centerY() + 5.5f * d, cancelText);

        // 沿用上次区域按钮
        if (hasPrev && !dragging && !hasSel) {
            canvas.drawRoundRect(reuseRect, 10 * d, 10 * d, sizeBgPaint);
            Paint reuseText = new Paint(textPaint);
            reuseText.setColor(0xFFFFC857);
            canvas.drawText(reuseLabel, reuseRect.centerX(), reuseRect.centerY() + 5.5f * d, reuseText);
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (finished) return true;
        float x = e.getX(), y = e.getY();
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                if (cancelRect.contains(x, y)) {
                    finished = true;
                    listener.onCancel();
                    return true;
                }
                if (hasPrev && reuseRect.contains(x, y)) {
                    finished = true;
                    listener.onReuse();
                    return true;
                }
                dragging = true;
                hasSel = false;
                downX = x;
                downY = y;
                curX = x;
                curY = y;
                updateSel();
                invalidate();
                return true;
            case MotionEvent.ACTION_MOVE:
                if (dragging) {
                    curX = x;
                    curY = y;
                    updateSel();
                    invalidate();
                }
                return true;
            case MotionEvent.ACTION_UP:
                if (dragging) {
                    dragging = false;
                    curX = x;
                    curY = y;
                    updateSel();
                    invalidate();
                    if (sel.width() >= 48f * d && sel.height() >= 48f * d) {
                        finished = true;
                        Rect out = new Rect(Math.round(sel.left), Math.round(sel.top), Math.round(sel.right), Math.round(sel.bottom));
                        listener.onRegion(out, getWidth(), getHeight());
                    } else if (hasSel) {
                        hasSel = false;
                        invalidate();
                    }
                }
                return true;
            case MotionEvent.ACTION_CANCEL:
                dragging = false;
                hasSel = false;
                invalidate();
                return true;
            default:
                return super.onTouchEvent(e);
        }
    }
}
