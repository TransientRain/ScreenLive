package com.screenlive.app;

import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.os.Handler;
import android.os.HandlerThread;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 把 VirtualDisplay 的整屏帧（SurfaceTexture，OES 纹理）裁剪出框选区域，
 * 通过 GL 画到编码器输入 Surface 上（尺寸 = 裁剪区域大小，可缩放）。
 * 全部在独立的 GL 线程上跑；只取最新帧，不排队，延迟优先。
 */
public final class GlRenderer implements SurfaceTexture.OnFrameAvailableListener {
    private static final int EGL_RECORDABLE_ANDROID = 0x3142;
    private static final int EGL_OPENGL_ES2_BIT = 0x0004;

    private static final String VERTEX_SHADER =
            "uniform mat4 uTexMatrix;\n" +
            "attribute vec4 aPos;\n" +
            "attribute vec2 aTex;\n" +
            "varying vec2 vTex;\n" +
            "void main() {\n" +
            "  gl_Position = aPos;\n" +
            "  vTex = (uTexMatrix * vec4(aTex, 0.0, 1.0)).xy;\n" +
            "}\n";

    private static final String FRAGMENT_SHADER =
            "#extension GL_OES_EGL_image_external : require\n" +
            "precision mediump float;\n" +
            "varying vec2 vTex;\n" +
            "uniform samplerExternalOES sTexture;\n" +
            "void main() {\n" +
            "  gl_FragColor = texture2D(sTexture, vTex);\n" +
            "}\n";

    private final Surface encoderSurface;
    private final int frameW, frameH;
    private final int outW, outH;
    private final float u0, v0, u1, v1;

    private HandlerThread thread;
    private Handler handler;
    private int texId = -1;
    private EGLDisplay eglDisplay = EGL14.EGL_NO_DISPLAY;
    private EGLContext eglContext = EGL14.EGL_NO_CONTEXT;
    private EGLSurface eglSurface = EGL14.EGL_NO_SURFACE;
    private SurfaceTexture surfaceTexture;
    private Surface inputSurface;
    private int program;
    private int aPos, aTex, uTexMatrix;
    private FloatBuffer posBuf, texBuf;
    private final float[] texMatrix = new float[16];
    private volatile boolean running;
    private boolean drawScheduled;
    private volatile String error;
    /** 上一次真正送编码器的时间戳（ns），用于把 60fps 的屏幕回调限流到目标帧率。 */
    private long lastDrawNs;
    /** 目标帧率（自适应码率可在直播中调整，默认 30）。 */
    private volatile int targetFps = 30;

    /** 直播中动态调整渲染帧率上限。 */
    public void setTargetFps(int fps) {
        this.targetFps = Math.max(5, Math.min(60, fps));
    }

    public GlRenderer(Surface encoderSurface, int displayW, int displayH, Rect crop, int outW, int outH) {
        this.encoderSurface = encoderSurface;
        this.frameW = displayW;
        this.frameH = displayH;
        this.outW = outW;
        this.outH = outH;
        float l = Math.max(0f, Math.min(1f, crop.left / (float) displayW));
        float r = Math.max(0f, Math.min(1f, crop.right / (float) displayW));
        float t = Math.max(0f, Math.min(1f, crop.top / (float) displayH));
        float b = Math.max(0f, Math.min(1f, crop.bottom / (float) displayH));
        this.u0 = l;
        this.u1 = r;
        // 屏幕坐标 y 向下，GL 纹理坐标 v 向上
        this.v0 = 1f - b;
        this.v1 = 1f - t;
    }

    public void start() throws Exception {
        final CountDownLatch latch = new CountDownLatch(1);
        final Throwable[] err = new Throwable[1];
        thread = new HandlerThread("sl-gl");
        thread.start();
        handler = new Handler(thread.getLooper());
        handler.post(() -> {
            try {
                initEgl();
                initGl();
            } catch (Throwable t) {
                err[0] = t;
            } finally {
                latch.countDown();
            }
        });
        if (!latch.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("GL 初始化超时");
        if (err[0] != null) throw new IllegalStateException("GL 初始化失败: " + err[0]);
        running = true;
    }

    private void initEgl() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) throw new IllegalStateException("eglGetDisplay failed");
        int[] ver = new int[2];
        if (!EGL14.eglInitialize(eglDisplay, ver, 0, ver, 1)) throw new IllegalStateException("eglInitialize failed");
        int[] cfgAttrib = {
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT,
                EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_NONE
        };
        EGLConfig[] configs = new EGLConfig[1];
        int[] num = new int[1];
        if (!EGL14.eglChooseConfig(eglDisplay, cfgAttrib, 0, configs, 0, 1, num, 0) || num[0] < 1) {
            throw new IllegalStateException("eglChooseConfig failed");
        }
        int[] ctxAttrib = {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE};
        eglContext = EGL14.eglCreateContext(eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT, ctxAttrib, 0);
        if (eglContext == null || eglContext == EGL14.EGL_NO_CONTEXT) throw new IllegalStateException("eglCreateContext failed");
        int[] surfAttrib = {EGL14.EGL_NONE};
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, configs[0], encoderSurface, surfAttrib, 0);
        if (eglSurface == null || eglSurface == EGL14.EGL_NO_SURFACE) throw new IllegalStateException("eglCreateWindowSurface failed");
        if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) throw new IllegalStateException("eglMakeCurrent failed");
    }

    private void initGl() {
        int[] tex = new int[1];
        GLES20.glGenTextures(1, tex, 0);
        texId = tex[0];
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

        surfaceTexture = new SurfaceTexture(texId);
        surfaceTexture.setDefaultBufferSize(frameW, frameH);
        surfaceTexture.setOnFrameAvailableListener(this, handler);
        inputSurface = new Surface(surfaceTexture);

        int vs = compile(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER);
        int fs = compile(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER);
        program = GLES20.glCreateProgram();
        GLES20.glAttachShader(program, vs);
        GLES20.glAttachShader(program, fs);
        GLES20.glLinkProgram(program);
        int[] linked = new int[1];
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linked, 0);
        if (linked[0] == 0) throw new IllegalStateException("link program failed: " + GLES20.glGetProgramInfoLog(program));
        GLES20.glUseProgram(program);
        aPos = GLES20.glGetAttribLocation(program, "aPos");
        aTex = GLES20.glGetAttribLocation(program, "aTex");
        uTexMatrix = GLES20.glGetUniformLocation(program, "uTexMatrix");
        GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "sTexture"), 0);

        float[] pos = {-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f};
        float[] tc = {u0, v0, u1, v0, u0, v1, u1, v1};
        posBuf = ByteBuffer.allocateDirect(pos.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        posBuf.put(pos).position(0);
        texBuf = ByteBuffer.allocateDirect(tc.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        texBuf.put(tc).position(0);

        GLES20.glViewport(0, 0, outW, outH);
        GLES20.glDisable(GLES20.GL_BLEND);
        GLES20.glDisable(GLES20.GL_DEPTH_TEST);
    }

    private static int compile(int type, String src) {
        int s = GLES20.glCreateShader(type);
        GLES20.glShaderSource(s, src);
        GLES20.glCompileShader(s);
        int[] ok = new int[1];
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] == 0) throw new IllegalStateException("shader compile failed: " + GLES20.glGetShaderInfoLog(s));
        return s;
    }

    @Override
    public void onFrameAvailable(SurfaceTexture st) {
        if (!running || drawScheduled) return;
        drawScheduled = true;
        handler.post(() -> {
            drawScheduled = false;
            if (running) drawFrame();
        });
    }

    private void drawFrame() {
        try {
            // updateTexImage 必须每帧都调用（即使丢弃），否则会堵住 SurfaceTexture 生产端
            surfaceTexture.updateTexImage();
            surfaceTexture.getTransformMatrix(texMatrix);
            // 屏幕回调通常是 60fps，这里按目标帧率限流：间隔不足的帧直接丢弃，不送编码器。
            // 留 15% 容差，避免 60Hz 屏幕在 33.3ms 附近来回抖动导致连续丢两帧掉到 20fps。
            long nowNs = System.nanoTime();
            long minGapNs = (1_000_000_000L / Math.max(5, targetFps)) * 85L / 100L;
            if (lastDrawNs != 0 && nowNs - lastDrawNs < minGapNs) {
                return;
            }
            lastDrawNs = nowNs;
            long tsNs = surfaceTexture.getTimestamp();
            if (tsNs <= 0) tsNs = nowNs;
            EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, tsNs);

            GLES20.glViewport(0, 0, outW, outH);
            GLES20.glUseProgram(program);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId);
            GLES20.glUniformMatrix4fv(uTexMatrix, 1, false, texMatrix, 0);
            GLES20.glEnableVertexAttribArray(aPos);
            GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, posBuf);
            GLES20.glEnableVertexAttribArray(aTex);
            GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 0, texBuf);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
            GLES20.glDisableVertexAttribArray(aPos);
            GLES20.glDisableVertexAttribArray(aTex);
            if (!EGL14.eglSwapBuffers(eglDisplay, eglSurface)) {
                error = "eglSwapBuffers failed: 0x" + Integer.toHexString(EGL14.eglGetError());
            }
        } catch (Throwable t) {
            error = "draw: " + t;
        }
    }

    public Surface getInputSurface() {
        return inputSurface;
    }

    public String getError() {
        return error;
    }

    public void stop() {
        running = false;
        final CountDownLatch latch = new CountDownLatch(1);
        if (handler != null) {
            handler.post(() -> {
                try {
                    if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                        EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                        if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface);
                        if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext);
                        EGL14.eglReleaseThread();
                        EGL14.eglTerminate(eglDisplay);
                    }
                } catch (Throwable ignore) {
                }
                try {
                    if (surfaceTexture != null) surfaceTexture.release();
                } catch (Throwable ignore) {
                }
                try {
                    if (inputSurface != null) inputSurface.release();
                } catch (Throwable ignore) {
                }
                eglDisplay = EGL14.EGL_NO_DISPLAY;
                eglContext = EGL14.EGL_NO_CONTEXT;
                eglSurface = EGL14.EGL_NO_SURFACE;
                latch.countDown();
            });
        } else {
            latch.countDown();
        }
        try {
            latch.await(2, TimeUnit.SECONDS);
        } catch (InterruptedException ignore) {
        }
        if (thread != null) {
            thread.quitSafely();
            try {
                thread.join(500);
            } catch (InterruptedException ignore) {
            }
            thread = null;
        }
        handler = null;
    }
}
