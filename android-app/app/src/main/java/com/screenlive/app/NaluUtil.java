package com.screenlive.app;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** H.264 NAL 工具：Annex-B / AVCC 互转，AVCDecoderConfigurationRecord 生成。 */
final class NaluUtil {
    private NaluUtil() {}

    static boolean hasAnnexBStartCode(byte[] d) {
        return d != null && d.length >= 3 && d[0] == 0 && d[1] == 0 && (d[2] == 1 || (d.length >= 4 && d[2] == 0 && d[3] == 1));
    }

    private static int findStartCode(byte[] d, int from) {
        for (int i = from; i + 2 < d.length; i++) {
            if (d[i] == 0 && d[i + 1] == 0) {
                if (d[i + 2] == 1) return i;
                if (i + 3 < d.length && d[i + 2] == 0 && d[i + 3] == 1) return i;
            }
        }
        return -1;
    }

    /** 按起始码切出裸 NAL（不含起始码）；没有起始码时整块当作一个 NAL。 */
    static List<byte[]> splitAnnexB(byte[] d) {
        List<byte[]> out = new ArrayList<>();
        if (d == null || d.length == 0) return out;
        int i = findStartCode(d, 0);
        if (i < 0) {
            out.add(Arrays.copyOf(d, d.length));
            return out;
        }
        int n = d.length;
        while (i >= 0) {
            int scLen = (d[i + 2] == 1) ? 3 : 4;
            int nalStart = i + scLen;
            int next = findStartCode(d, nalStart);
            int nalEnd = (next < 0) ? n : next;
            if (nalEnd > nalStart) out.add(Arrays.copyOfRange(d, nalStart, nalEnd));
            i = next;
        }
        return out;
    }

    private static boolean isValidAvcc(byte[] d) {
        int pos = 0;
        while (pos + 4 <= d.length) {
            long len = ((d[pos] & 0xFFL) << 24) | ((d[pos + 1] & 0xFFL) << 16) | ((d[pos + 2] & 0xFFL) << 8) | (d[pos + 3] & 0xFFL);
            if (len <= 0 || len > d.length) return false;
            pos += 4 + (int) len;
        }
        return pos == d.length && pos > 0;
    }

    /** 把编码器输出统一成 AVCC（每个 NAL 前 4 字节大端长度）。 */
    static byte[] toAvcc(byte[] data) {
        if (data == null || data.length == 0) return data;
        if (hasAnnexBStartCode(data)) {
            List<byte[]> nals = splitAnnexB(data);
            ByteArrayOutputStream bos = new ByteArrayOutputStream(data.length + nals.size() * 4);
            for (byte[] nal : nals) {
                writeInt(bos, nal.length);
                bos.write(nal, 0, nal.length);
            }
            return bos.toByteArray();
        }
        if (isValidAvcc(data)) return data;
        // 没起始码也不是合法 AVCC：当单个裸 NAL 包一层长度
        ByteArrayOutputStream bos = new ByteArrayOutputStream(data.length + 4);
        writeInt(bos, data.length);
        bos.write(data, 0, data.length);
        return bos.toByteArray();
    }

    /** 统一拆 NAL：Annex-B（起始码）/ AVCC（4 字节长度）/ 单个裸 NAL 都支持。 */
    static List<byte[]> splitNals(byte[] data) {
        if (data == null || data.length == 0) return new ArrayList<>();
        if (hasAnnexBStartCode(data)) return splitAnnexB(data);
        if (isValidAvcc(data)) {
            List<byte[]> out = new ArrayList<>();
            int pos = 0;
            while (pos + 4 <= data.length) {
                int len = ((data[pos] & 0xFF) << 24) | ((data[pos + 1] & 0xFF) << 16) | ((data[pos + 2] & 0xFF) << 8) | (data[pos + 3] & 0xFF);
                if (len <= 0 || pos + 4 + len > data.length) break;
                out.add(Arrays.copyOfRange(data, pos + 4, pos + 4 + len));
                pos += 4 + len;
            }
            if (!out.isEmpty()) return out;
        }
        List<byte[]> one = new ArrayList<>(1);
        one.add(data);
        return one;
    }

    /** 从 csd-0 / csd-1（可能带起始码、可能含多个 NAL）里挑出 SPS / PPS。 */
    static void extractParamSets(byte[] data, byte[][] outSps, byte[][] outPps) {
        if (data == null || data.length == 0) return;
        List<byte[]> nals = splitNals(data);
        for (byte[] nal : nals) {
            if (nal.length == 0) continue;
            int type = nal[0] & 0x1F;
            if (type == 7 && outSps[0] == null) outSps[0] = nal;
            else if (type == 8 && outPps[0] == null) outPps[0] = nal;
        }
    }

    static byte[] buildAvcConfig(byte[] sps, byte[] pps) {
        ByteArrayOutputStream b = new ByteArrayOutputStream(64 + sps.length + pps.length);
        b.write(1); // configurationVersion
        b.write(sps.length > 3 ? (sps[1] & 0xFF) : 0x42); // AVCProfileIndication
        b.write(sps.length > 3 ? (sps[2] & 0xFF) : 0x00); // profile_compatibility
        b.write(sps.length > 3 ? (sps[3] & 0xFF) : 0x1F); // AVCLevelIndication
        b.write(0xFF); // 6 bits reserved + lengthSizeMinusOne = 3 (4 字节长度)
        b.write(0xE1); // 3 bits reserved + numOfSequenceParameterSets = 1
        b.write((sps.length >> 8) & 0xFF);
        b.write(sps.length & 0xFF);
        b.write(sps, 0, sps.length);
        b.write(0x01); // numOfPictureParameterSets
        b.write((pps.length >> 8) & 0xFF);
        b.write(pps.length & 0xFF);
        b.write(pps, 0, pps.length);
        return b.toByteArray();
    }

    /**
     * 从 AVCDecoderConfigurationRecord 里取出 SPS/PPS，以 4 字节长度前缀拼到 avcc 关键帧前。
     * 用于在码流内携带参数集（in-band SPS/PPS），分辨率变化时中间件能直接识别。
     */
    static byte[] withParamSets(byte[] avcConfig, byte[] avcc) {
        if (avcConfig == null || avcConfig.length < 7 || avcc == null) return avcc;
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream(avcc.length + 128);
            int pos = 5; // skip version/profile/compat/level/lengthSize
            int numSps = avcConfig[pos++] & 0x1F;
            for (int i = 0; i < numSps && pos + 2 <= avcConfig.length; i++) {
                int len = ((avcConfig[pos] & 0xFF) << 8) | (avcConfig[pos + 1] & 0xFF);
                pos += 2;
                if (pos + len > avcConfig.length) return avcc;
                writeInt(out, len);
                out.write(avcConfig, pos, len);
                pos += len;
            }
            if (pos >= avcConfig.length) return out.toByteArray();
            int numPps = avcConfig[pos++] & 0xFF;
            for (int i = 0; i < numPps && pos + 2 <= avcConfig.length; i++) {
                int len = ((avcConfig[pos] & 0xFF) << 8) | (avcConfig[pos + 1] & 0xFF);
                pos += 2;
                if (pos + len > avcConfig.length) break;
                writeInt(out, len);
                out.write(avcConfig, pos, len);
                pos += len;
            }
            out.write(avcc, 0, avcc.length);
            return out.toByteArray();
        } catch (Throwable ignore) {
            return avcc;
        }
    }

    private static void writeInt(ByteArrayOutputStream b, int v) {
        b.write((v >>> 24) & 0xFF);
        b.write((v >>> 16) & 0xFF);
        b.write((v >>> 8) & 0xFF);
        b.write(v & 0xFF);
    }
}
