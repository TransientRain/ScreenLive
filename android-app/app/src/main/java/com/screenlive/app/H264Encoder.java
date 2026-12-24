package com.screenlive.app;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Surface;

import java.nio.ByteBuffer;

/**
 * 硬件 H.264 编码器（MediaCodec Surface 输入）。
 * 参数：CBR、低延迟（无 B 帧）、1 秒一个关键帧、静止画面每 1 秒重复上一帧保活。
 */
public final class H264Encoder {
    public interface Callback {
        void onConfig(byte[] sps, byte[] pps);
        void onFrame(byte[] data, long ptsUs, boolean key);
        void onError(String msg);
    }

    private final int width;
    private final int height;
    private final int bitrate;
    private final int fps;
    private final int keyIntervalSec;
    private final Callback cb;

    private MediaCodec codec;
    private Surface inputSurface;
    private HandlerThread thread;
    private Handler encHandler;

    private byte[] sps;
    private byte[] pps;
    private boolean configSent;

    public H264Encoder(int width, int height, int bitrate, int fps, int keyIntervalSec, Callback cb) {
        this.width = width;
        this.height = height;
        this.bitrate = bitrate;
        this.fps = fps;
        this.keyIntervalSec = keyIntervalSec;
        this.cb = cb;
    }

    public void start() throws Exception {
        thread = new HandlerThread("sl-enc");
        thread.start();
        // 先按低延迟参数配置（CBR + Baseline + 静止重复帧），个别编码器不接受时退回基础参数
        try {
            configureCodec(true);
        } catch (Throwable first) {
            try {
                if (codec != null) codec.release();
            } catch (Throwable ignore) {
            }
            configureCodec(false);
        }
        encHandler = new Handler(thread.getLooper());
        final MediaCodec enc = codec;
        codec.setCallback(new MediaCodec.Callback() {
            @Override
            public void onInputBufferAvailable(MediaCodec c, int index) {
                // surface 输入模式不会回调
            }

            @Override
            public void onOutputBufferAvailable(MediaCodec c, int index, MediaCodec.BufferInfo info) {
                try {
                    ByteBuffer buf = c.getOutputBuffer(index);
                    if (buf != null && info.size > 0) {
                        buf.position(info.offset);
                        buf.limit(info.offset + info.size);
                        byte[] data = new byte[info.size];
                        buf.get(data);
                        if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                            handleCsd(data);
                        } else if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) == 0) {
                            boolean key = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                            cb.onFrame(data, info.presentationTimeUs, key);
                        }
                    }
                } catch (Throwable t) {
                    cb.onError("encoder output: " + t);
                } finally {
                    try {
                        c.releaseOutputBuffer(index, false);
                    } catch (Throwable ignore) {
                    }
                }
            }

            @Override
            public void onError(MediaCodec c, MediaCodec.CodecException e) {
                cb.onError("encoder error: " + e.getMessage());
            }

            @Override
            public void onOutputFormatChanged(MediaCodec c, MediaFormat format) {
                try {
                    ByteBuffer b0 = format.getByteBuffer("csd-0");
                    if (b0 != null) {
                        byte[] d = new byte[b0.remaining()];
                        b0.get(d);
                        handleCsd(d);
                    }
                    ByteBuffer b1 = format.getByteBuffer("csd-1");
                    if (b1 != null) {
                        byte[] d = new byte[b1.remaining()];
                        b1.get(d);
                        handleCsd(d);
                    }
                } catch (Throwable t) {
                    cb.onError("encoder csd: " + t);
                }
            }
        }, encHandler);
        enc.start();
    }

    /** 请求立刻产出一个关键帧（队列溢出丢帧后调用，恢复时间从最多 1 秒压到几十毫秒）。 */
    public void requestKeyFrame() {
        Handler h = encHandler;
        final MediaCodec c = codec;
        if (h == null || c == null) return;
        h.post(() -> {
            try {
                Bundle b = new Bundle();
                b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
                c.setParameters(b);
            } catch (Throwable ignore) {
            }
        });
    }

    /** 运行时修改目标码率（自适应码率用，不需要重建编码器）。 */
    public void setBitrate(final int bps) {
        Handler h = encHandler;
        final MediaCodec c = codec;
        if (h == null || c == null) return;
        h.post(() -> {
            try {
                Bundle b = new Bundle();
                b.putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bps);
                c.setParameters(b);
            } catch (Throwable ignore) {
            }
        });
    }

    private void configureCodec(boolean lowLatency) throws Exception {
        codec = MediaCodec.createEncoderByType("video/avc");
        MediaFormat fmt = MediaFormat.createVideoFormat("video/avc", width, height);
        fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        fmt.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
        fmt.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, keyIntervalSec);
        if (lowLatency) {
            try {
                fmt.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline);
            } catch (Throwable ignore) {
            }
            try {
                fmt.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);
            } catch (Throwable ignore) {
            }
            try {
                // 输入 surface 没新帧时，每 1 秒重复上一帧，屏幕静止时 RTMP 也有数据
                fmt.setInteger(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 1_000_000);
            } catch (Throwable ignore) {
            }
        }
        codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        inputSurface = codec.createInputSurface();
    }

    private synchronized void handleCsd(byte[] data) {
        byte[][] s = new byte[1][];
        byte[][] p = new byte[1][];
        NaluUtil.extractParamSets(data, s, p);
        if (s[0] != null) sps = s[0];
        if (p[0] != null) pps = p[0];
        if (sps != null && pps != null && !configSent) {
            configSent = true;
            cb.onConfig(sps, pps);
        }
    }

    public Surface getInputSurface() {
        return inputSurface;
    }

    public void stop() {
        try {
            if (codec != null) {
                codec.stop();
                codec.release();
            }
        } catch (Throwable ignore) {
        }
        codec = null;
        inputSurface = null;
        encHandler = null;
        if (thread != null) {
            thread.quitSafely();
            thread = null;
        }
    }
}
