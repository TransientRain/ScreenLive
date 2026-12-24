package com.screenlive.app;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 极简 RTMP 推流客户端（仅发布 H.264 视频 + FLV AVC 封装），直接对接 MediaMTX 1935。
 * 特点：TCP_NODELAY、小发送缓冲、每帧立即写出、积压时丢帧到下一个关键帧，延迟优先。
 */
public final class RtmpPublisher {
    public interface Listener {
        void onState(String state);
        void onError(String err);
    }

    public static final class Frame {
        public final byte[] data;
        public final long ptsUs;
        public final boolean key;

        public Frame(byte[] data, long ptsUs, boolean key) {
            this.data = data;
            this.ptsUs = ptsUs;
            this.key = key;
        }
    }

    private static final int MSG_SET_CHUNK = 1;
    private static final int MSG_USER_CONTROL = 4;
    private static final int MSG_VIDEO = 9;
    private static final int MSG_DATA_AMF0 = 18;
    private static final int MSG_CMD_AMF0 = 20;
    private static final int MSG_CMD_AMF3 = 17;
    private static final int OUT_CHUNK_SIZE = 4096;
    private static final int OUT_CSID_CONTROL = 2;
    private static final int OUT_CSID_COMMAND = 3;
    private static final int OUT_CSID_VIDEO = 6;

    private final String host;
    private final int port;
    private final String app;
    private final String streamName;
    private final Listener listener;

    private Socket socket;
    private InputStream in;
    private OutputStream out;
    private final Object outLock = new Object();

    private volatile int inChunkSize = 128;
    private final Map<Integer, ChunkState> inStates = new HashMap<>();

    private final Object stateLock = new Object();
    private boolean connectOk, createOk, publishOk;
    private boolean connectFail, createFail, publishFail;
    private String connectErr = "", createErr = "", publishErr = "";
    private int streamId = 1;

    private Thread readerThread;
    private Thread writerThread;
    private static final class Entry {
        final Frame frame;
        final byte[] config;

        Entry(Frame frame, byte[] config) {
            this.frame = frame;
            this.config = config;
        }
    }

    private final ArrayBlockingQueue<Entry> queue = new ArrayBlockingQueue<>(6);
    private volatile boolean closed;
    private volatile boolean dropUntilKey;
    private volatile byte[] avcConfig;
    private byte[] writtenConfig;
    private long basePtsUs = -1;
    private long lastRelMs = -1;
    private final AtomicLong droppedFrames = new AtomicLong();
    private final AtomicLong sentFrames = new AtomicLong();
    private final AtomicLong sentBytes = new AtomicLong();
    /** 队列溢出（丢帧）回调：用来立刻向编码器要关键帧（A1），并给自适应码率提供信号（A2）。 */
    private volatile Runnable overflowListener;
    private long lastOverflowNotifyMs;

    private static final class ChunkState {
        long msgTs;
        long tsDelta;
        int len;
        int type;
        int streamId;
        int received;
        byte[] payload;
    }

    public RtmpPublisher(String host, int port, String app, String streamName, Listener listener) {
        this.host = host;
        this.port = port;
        this.app = app;
        this.streamName = streamName;
        this.listener = listener;
    }

    // ------------------------------------------------------------------ connect

    public void connect() throws IOException {
        socket = new Socket();
        socket.setTcpNoDelay(true);
        try {
            socket.setSendBufferSize(32 * 1024);
        } catch (Throwable ignore) {
        }
        socket.connect(new InetSocketAddress(host, port), 5000);
        socket.setSoTimeout(6000);
        in = new BufferedInputStream(socket.getInputStream(), 32 * 1024);
        out = new BufferedOutputStream(socket.getOutputStream(), 32 * 1024);

        handshake();
        socket.setSoTimeout(0);

        readerThread = new Thread(this::readerLoop, "sl-rtmp-reader");
        readerThread.setDaemon(true);
        readerThread.start();

        sendSetChunkSize(OUT_CHUNK_SIZE);
        sendConnectCommand();
        waitFor(0, 5000);

        sendCreateStreamCommand();
        waitFor(1, 5000);

        sendPublishCommand();
        waitFor(2, 5000);

        listener.onState("已连接服务器并发布成功");
    }

    public void startWriter() {
        if (writerThread != null) return;
        writerThread = new Thread(this::writerLoop, "sl-rtmp-writer");
        writerThread.setDaemon(true);
        writerThread.start();
    }

    /** 编码器 csd 解析完后调用，传入 AVCDecoderConfigurationRecord */
    public void setAvcConfig(byte[] config) {
        this.avcConfig = config;
    }

    /** 队列溢出时回调（在产生帧的线程上调用，回调里不要做阻塞操作）。 */
    public void setOverflowListener(Runnable r) {
        this.overflowListener = r;
    }

    public long getDroppedFrames() { return droppedFrames.get(); }
    public long getSentFrames() { return sentFrames.get(); }
    public long getSentBytes() { return sentBytes.get(); }

    private void notifyOverflow() {
        Runnable r = overflowListener;
        if (r == null) return;
        long now = System.currentTimeMillis();
        if (now - lastOverflowNotifyMs < 200) return;
        lastOverflowNotifyMs = now;
        try {
            r.run();
        } catch (Throwable ignore) {
        }
    }

    public void offer(Frame f) {
        if (closed) return;
        byte[] cfg = avcConfig;
        if (cfg == null) {
            droppedFrames.incrementAndGet();
            return;
        }
        Entry e = new Entry(f, cfg);
        if (queue.remainingCapacity() == 0) {
            queue.clear();
            dropUntilKey = true;
            droppedFrames.incrementAndGet();
            notifyOverflow();
        }
        if (dropUntilKey) {
            if (!f.key) {
                droppedFrames.incrementAndGet();
                return;
            }
            dropUntilKey = false;
        }
        if (!queue.offer(e)) {
            if (f.key) {
                queue.clear();
                queue.offer(e);
                notifyOverflow();
            } else {
                droppedFrames.incrementAndGet();
                if (queue.remainingCapacity() == 0) notifyOverflow();
            }
        }
    }

    public void close() {
        if (closed) return;
        closed = true;
        synchronized (stateLock) {
            if (!connectOk) connectFail = true;
            if (!createOk) createFail = true;
            if (!publishOk) publishFail = true;
            stateLock.notifyAll();
        }
        queue.clear();
        try {
            if (socket != null) socket.close();
        } catch (Throwable ignore) {
        }
        if (writerThread != null) writerThread.interrupt();
        if (readerThread != null) readerThread.interrupt();
    }

    private void waitFor(int which, long timeoutMs) throws IOException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        synchronized (stateLock) {
            while (true) {
                boolean ok, fail;
                String err;
                if (which == 0) {
                    ok = connectOk; fail = connectFail; err = connectErr;
                } else if (which == 1) {
                    ok = createOk; fail = createFail; err = createErr;
                } else {
                    ok = publishOk; fail = publishFail; err = publishErr;
                }
                if (ok) return;
                if (fail) throw new IOException(err.isEmpty() ? "handshake rejected" : err);
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) throw new IOException("timeout waiting " + (which == 0 ? "connect" : which == 1 ? "createStream" : "publish"));
                try {
                    stateLock.wait(left);
                } catch (InterruptedException e) {
                    throw new IOException("interrupted");
                }
            }
        }
    }

    // ------------------------------------------------------------------ handshake / commands

    private void handshake() throws IOException {
        byte[] c1 = new byte[1536];
        c1[0] = 0; c1[1] = 0; c1[2] = 0; c1[3] = 0; // time
        for (int i = 8; i < c1.length; i++) c1[i] = (byte) (i * 31 + 7); // 伪随机
        out.write(0x03);
        out.write(c1);
        out.flush();

        int s0 = in.read();
        if (s0 != 3) throw new IOException("bad rtmp version " + s0);
        byte[] s1 = new byte[1536];
        readFully(s1, 0, s1.length);
        byte[] s2 = new byte[1536];
        readFully(s2, 0, s2.length);
        // 简单握手：C2 = S1 原样回显
        out.write(s1);
        out.flush();
    }

    private void sendSetChunkSize(int size) throws IOException {
        byte[] p = new byte[4];
        p[0] = (byte) ((size >>> 24) & 0xFF);
        p[1] = (byte) ((size >>> 16) & 0xFF);
        p[2] = (byte) ((size >>> 8) & 0xFF);
        p[3] = (byte) (size & 0xFF);
        writeMessage(MSG_SET_CHUNK, OUT_CSID_CONTROL, 0, 0, p);
    }

    private void sendConnectCommand() throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        amfString(b, "connect");
        amfNumber(b, 1);
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("app", app);
        props.put("type", "nonprivate");
        props.put("flashVer", "FMLE/3.0 (compatible; FMSc/1.0)");
        props.put("tcUrl", "rtmp://" + host + ":" + port + "/" + app);
        props.put("fpad", Boolean.FALSE);
        props.put("capabilities", 15.0);
        props.put("audioCodecs", 0.0);
        props.put("videoCodecs", 128.0);
        props.put("videoFunction", 1.0);
        amfObject(b, props);
        writeMessage(MSG_CMD_AMF0, OUT_CSID_COMMAND, 0, 0, b.toByteArray());
    }

    private void sendCreateStreamCommand() throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        amfString(b, "createStream");
        amfNumber(b, 2);
        amfNull(b);
        writeMessage(MSG_CMD_AMF0, OUT_CSID_COMMAND, 0, 0, b.toByteArray());
    }

    private void sendPublishCommand() throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        amfString(b, "publish");
        amfNumber(b, 3);
        amfNull(b);
        amfString(b, streamName);
        amfString(b, "live");
        writeMessage(MSG_CMD_AMF0, OUT_CSID_COMMAND, 0, streamId, b.toByteArray());
    }

    private void writeMessage(int type, int csid, long ts, int msgStreamId, byte[] payload) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream(payload.length + 32);
        int ts24 = (int) (ts & 0xFFFFFF);
        b.write(csid & 0x3F); // fmt = 0
        b.write((ts24 >>> 16) & 0xFF);
        b.write((ts24 >>> 8) & 0xFF);
        b.write(ts24 & 0xFF);
        b.write((payload.length >>> 16) & 0xFF);
        b.write((payload.length >>> 8) & 0xFF);
        b.write(payload.length & 0xFF);
        b.write(type & 0xFF);
        b.write(msgStreamId & 0xFF);
        b.write((msgStreamId >>> 8) & 0xFF);
        b.write((msgStreamId >>> 16) & 0xFF);
        b.write((msgStreamId >>> 24) & 0xFF);
        int pos = 0;
        while (pos < payload.length) {
            int n = Math.min(OUT_CHUNK_SIZE, payload.length - pos);
            if (pos > 0) b.write(0xC0 | (csid & 0x3F)); // fmt = 3 续包
            b.write(payload, pos, n);
            pos += n;
        }
        byte[] bytes = b.toByteArray();
        synchronized (outLock) {
            out.write(bytes);
            out.flush();
        }
        sentBytes.addAndGet(bytes.length);
    }

    // ------------------------------------------------------------------ video writer

    private void writerLoop() {
        while (!closed) {
            Entry e;
            try {
                e = queue.poll(500, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ex) {
                break;
            }
            if (e == null) continue;
            try {
                writeVideoFrame(e.frame, e.config);
            } catch (Throwable t) {
                if (!closed) {
                    listener.onError("发送失败: " + t.getMessage());
                    close();
                }
                break;
            }
        }
    }

    private void writeVideoFrame(Frame f, byte[] cfg) throws IOException {
        if (cfg == null) return;
        // AVC 序列头：首帧以及旋转/重建导致参数集变化时，先于对应帧写出
        if (writtenConfig == null || !Arrays.equals(writtenConfig, cfg)) {
            byte[] seq = new byte[5 + cfg.length];
            seq[0] = 0x17; // key frame + AVC
            seq[1] = 0x00; // AVC sequence header
            // seq[2..4] = composition time 0
            System.arraycopy(cfg, 0, seq, 5, cfg.length);
            writeMessage(MSG_VIDEO, OUT_CSID_VIDEO, 0, streamId, seq);
            writtenConfig = cfg;
        }
        if (basePtsUs < 0) basePtsUs = f.ptsUs;
        long relMs = (f.ptsUs - basePtsUs) / 1000;
        if (relMs < 0) relMs = 0;
        if (relMs < lastRelMs) relMs = lastRelMs;
        else lastRelMs = relMs;
        byte[] avcc = NaluUtil.toAvcc(f.data);
        if (avcc == null || avcc.length == 0) return;
        // 关键帧里带上 SPS/PPS（in-band），分辨率变化时中间件/浏览器无需重建会话即可识别新参数集
        if (f.key) avcc = NaluUtil.withParamSets(cfg, avcc);
        byte[] payload = new byte[5 + avcc.length];
        payload[0] = (byte) (f.key ? 0x17 : 0x27); // 关键帧/非关键帧 + AVC
        payload[1] = 0x01; // AVC NALU
        System.arraycopy(avcc, 0, payload, 5, avcc.length);
        writeMessage(MSG_VIDEO, OUT_CSID_VIDEO, relMs, streamId, payload);
        sentFrames.incrementAndGet();
    }

    // ------------------------------------------------------------------ reader

    private void readerLoop() {
        try {
            while (!closed) {
                int b0 = in.read();
                if (b0 < 0) throw new EOFException("服务器关闭连接");
                int fmt = b0 >> 6;
                int csid = b0 & 0x3F;
                if (csid == 0) {
                    csid = in.read() + 64;
                } else if (csid == 1) {
                    int a = in.read();
                    int b = in.read();
                    csid = a + (b << 8) + 64;
                }
                ChunkState st = inStates.get(csid);
                if (st == null) {
                    st = new ChunkState();
                    inStates.put(csid, st);
                }
                if (fmt == 0) {
                    long ts = readU24();
                    int len = (int) readU24();
                    int type = readU8();
                    long sid = readU32LE();
                    if (ts == 0xFFFFFF) ts = readU32BE();
                    st.msgTs = ts;
                    st.tsDelta = 0;
                    st.len = len;
                    st.type = type;
                    st.streamId = (int) sid;
                    st.received = 0;
                    st.payload = new byte[len];
                } else if (fmt == 1) {
                    long delta = readU24();
                    int len = (int) readU24();
                    int type = readU8();
                    if (delta == 0xFFFFFF) delta = readU32BE();
                    st.tsDelta = delta;
                    st.msgTs += delta;
                    st.len = len;
                    st.type = type;
                    st.received = 0;
                    st.payload = new byte[len];
                } else if (fmt == 2) {
                    long delta = readU24();
                    if (delta == 0xFFFFFF) delta = readU32BE();
                    st.tsDelta = delta;
                    st.msgTs += delta;
                    st.received = 0;
                    st.payload = new byte[st.len];
                } else {
                    if (st.received == 0) {
                        st.msgTs += st.tsDelta;
                        st.payload = new byte[st.len];
                    }
                }
                int toRead = Math.min(inChunkSize, st.len - st.received);
                if (toRead > 0) {
                    readFully(st.payload, st.received, toRead);
                    st.received += toRead;
                }
                if (st.received >= st.len) {
                    st.received = 0;
                    handleMessage(st.type, st.msgTs, st.payload);
                }
            }
        } catch (Throwable t) {
            if (!closed) {
                boolean wasPublished;
                synchronized (stateLock) {
                    wasPublished = publishOk;
                    connectFail = createFail = publishFail = true;
                    if (connectErr.isEmpty()) connectErr = "连接中断: " + t.getMessage();
                    stateLock.notifyAll();
                }
                if (wasPublished) {
                    listener.onError("连接中断: " + t.getMessage());
                }
            }
        }
    }

    private void handleMessage(int type, long ts, byte[] payload) {
        if (type == MSG_SET_CHUNK && payload.length >= 4) {
            int v = ((payload[0] & 0xFF) << 24) | ((payload[1] & 0xFF) << 16) | ((payload[2] & 0xFF) << 8) | (payload[3] & 0xFF);
            v &= 0x7FFFFFFF;
            if (v > 0) inChunkSize = v;
            return;
        }
        if (type == MSG_USER_CONTROL && payload.length >= 6) {
            int evt = ((payload[0] & 0xFF) << 8) | (payload[1] & 0xFF);
            if (evt == 6) { // PingRequest -> PingResponse
                try {
                    byte[] pong = new byte[]{0, 7, payload[2], payload[3], payload[4], payload[5]};
                    writeMessage(MSG_USER_CONTROL, OUT_CSID_CONTROL, 0, 0, pong);
                } catch (Throwable ignore) {
                }
            }
            return;
        }
        if (type == MSG_CMD_AMF0 || type == MSG_DATA_AMF0 || type == MSG_CMD_AMF3) {
            int off = (type == MSG_CMD_AMF3 && payload.length > 0) ? 1 : 0;
            try {
                parseAmf(payload, off);
            } catch (Throwable ignore) {
            }
        }
    }

    private void parseAmf(byte[] d, int offset) {
        int[] pos = {offset};
        Object first = amfRead(d, pos);
        if (!(first instanceof String)) return;
        String name = (String) first;
        if ("_result".equals(name)) {
            Object tx = amfRead(d, pos);
            Object body = amfRead(d, pos);
            double txv = tx instanceof Number ? ((Number) tx).doubleValue() : -1;
            synchronized (stateLock) {
                if (txv == 1.0) {
                    connectOk = true;
                } else if (txv == 2.0) {
                    if (body instanceof Number) streamId = ((Number) body).intValue();
                    createOk = true;
                }
                stateLock.notifyAll();
            }
        } else if ("_error".equals(name)) {
            Object tx = amfRead(d, pos);
            amfRead(d, pos); // null
            Object info = amfRead(d, pos);
            double txv = tx instanceof Number ? ((Number) tx).doubleValue() : -1;
            String msg = String.valueOf(info);
            synchronized (stateLock) {
                if (txv == 1.0) {
                    connectFail = true;
                    connectErr = "connect error: " + msg;
                } else if (txv == 2.0) {
                    createFail = true;
                    createErr = "createStream error: " + msg;
                } else {
                    publishFail = true;
                    publishErr = "publish error: " + msg;
                }
                stateLock.notifyAll();
            }
        } else if ("onStatus".equals(name)) {
            amfRead(d, pos); // tx
            amfRead(d, pos); // null
            Object info = amfRead(d, pos);
            String code = "";
            String desc = "";
            if (info instanceof Map) {
                Object c = ((Map<?, ?>) info).get("code");
                Object de = ((Map<?, ?>) info).get("description");
                if (c != null) code = String.valueOf(c);
                if (de != null) desc = String.valueOf(de);
            }
            synchronized (stateLock) {
                if (code.contains("Publish.Start")) {
                    publishOk = true;
                } else if (code.contains("BadName") || code.contains("Failed") || code.contains("Denied") || code.contains("Rejected")) {
                    publishFail = true;
                    publishErr = code + " " + desc;
                } else if (!publishOk) {
                    publishFail = true;
                    publishErr = code + " " + desc;
                }
                stateLock.notifyAll();
            }
        }
    }

    private int readU8() throws IOException {
        int v = in.read();
        if (v < 0) throw new EOFException();
        return v;
    }

    private long readU24() throws IOException {
        long a = readU8();
        long b = readU8();
        long c = readU8();
        return (a << 16) | (b << 8) | c;
    }

    private long readU32BE() throws IOException {
        long a = readU8();
        long b = readU8();
        long c = readU8();
        long d = readU8();
        return (a << 24) | (b << 16) | (c << 8) | d;
    }

    private long readU32LE() throws IOException {
        long a = readU8();
        long b = readU8();
        long c = readU8();
        long d = readU8();
        return a | (b << 8) | (c << 16) | (d << 24);
    }

    private void readFully(byte[] buf, int off, int len) throws IOException {
        int got = 0;
        while (got < len) {
            int n = in.read(buf, off + got, len - got);
            if (n < 0) throw new EOFException();
            got += n;
        }
    }

    // ------------------------------------------------------------------ AMF0

    private static void amfString(ByteArrayOutputStream b, String s) {
        byte[] d = s.getBytes(StandardCharsets.UTF_8);
        b.write(0x02);
        b.write((d.length >> 8) & 0xFF);
        b.write(d.length & 0xFF);
        b.write(d, 0, d.length);
    }

    private static void amfNumber(ByteArrayOutputStream b, double v) {
        b.write(0x00);
        long bits = Double.doubleToLongBits(v);
        for (int i = 7; i >= 0; i--) b.write((int) ((bits >>> (i * 8)) & 0xFF));
    }

    private static void amfNull(ByteArrayOutputStream b) {
        b.write(0x05);
    }

    private static void amfObject(ByteArrayOutputStream b, Map<String, Object> m) {
        b.write(0x03);
        for (Map.Entry<String, Object> e : m.entrySet()) {
            byte[] k = e.getKey().getBytes(StandardCharsets.UTF_8);
            b.write((k.length >> 8) & 0xFF);
            b.write(k.length & 0xFF);
            b.write(k, 0, k.length);
            Object v = e.getValue();
            if (v instanceof String) amfString(b, (String) v);
            else if (v instanceof Number) amfNumber(b, ((Number) v).doubleValue());
            else if (v instanceof Boolean) {
                b.write(0x01);
                b.write(((Boolean) v) ? 1 : 0);
            } else amfNull(b);
        }
        b.write(0x00);
        b.write(0x00);
        b.write(0x09);
    }

    private static Object amfRead(byte[] d, int[] p) {
        if (p[0] >= d.length) return null;
        int t = d[p[0]++] & 0xFF;
        switch (t) {
            case 0: {
                if (p[0] + 8 > d.length) return null;
                long bits = 0;
                for (int i = 0; i < 8; i++) bits = (bits << 8) | (d[p[0] + i] & 0xFF);
                p[0] += 8;
                return Double.longBitsToDouble(bits);
            }
            case 1:
                return (d[p[0]++] & 0xFF) != 0;
            case 2: {
                int len = ((d[p[0]] & 0xFF) << 8) | (d[p[0] + 1] & 0xFF);
                p[0] += 2;
                String s = new String(d, p[0], len, StandardCharsets.UTF_8);
                p[0] += len;
                return s;
            }
            case 3: {
                Map<String, Object> m = new LinkedHashMap<>();
                while (p[0] + 3 <= d.length) {
                    if (d[p[0]] == 0 && d[p[0] + 1] == 0 && d[p[0] + 2] == 9) {
                        p[0] += 3;
                        break;
                    }
                    int klen = ((d[p[0]] & 0xFF) << 8) | (d[p[0] + 1] & 0xFF);
                    p[0] += 2;
                    String k = new String(d, p[0], klen, StandardCharsets.UTF_8);
                    p[0] += klen;
                    m.put(k, amfRead(d, p));
                }
                return m;
            }
            case 5:
            case 6:
                return null;
            case 7:
                p[0] += 2;
                return null;
            case 8: {
                p[0] += 4;
                Map<String, Object> m = new LinkedHashMap<>();
                while (p[0] + 3 <= d.length) {
                    if (d[p[0]] == 0 && d[p[0] + 1] == 0 && d[p[0] + 2] == 9) {
                        p[0] += 3;
                        break;
                    }
                    int klen = ((d[p[0]] & 0xFF) << 8) | (d[p[0] + 1] & 0xFF);
                    p[0] += 2;
                    String k = new String(d, p[0], klen, StandardCharsets.UTF_8);
                    p[0] += klen;
                    m.put(k, amfRead(d, p));
                }
                return m;
            }
            case 10: {
                int cnt = ((d[p[0]] & 0xFF) << 24) | ((d[p[0] + 1] & 0xFF) << 16) | ((d[p[0] + 2] & 0xFF) << 8) | (d[p[0] + 3] & 0xFF);
                p[0] += 4;
                List<Object> l = new ArrayList<>();
                for (int i = 0; i < cnt; i++) l.add(amfRead(d, p));
                return l;
            }
            case 11:
                p[0] += 10;
                return null;
            case 12: {
                int len = ((d[p[0]] & 0xFF) << 24) | ((d[p[0] + 1] & 0xFF) << 16) | ((d[p[0] + 2] & 0xFF) << 8) | (d[p[0] + 3] & 0xFF);
                p[0] += 4;
                String s = new String(d, p[0], len, StandardCharsets.UTF_8);
                p[0] += len;
                return s;
            }
            default:
                return null;
        }
    }
}
