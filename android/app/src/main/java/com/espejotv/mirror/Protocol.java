package com.espejotv.mirror;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;

/** Framing de vídeo sin cola: cada frame se escribe y se hace flush al momento. */
public final class Protocol {
    public static final byte[] MAGIC = new byte[] {'E', 'S', 'P', 'E', 'J', 'O', '0', '1'};
    public static final int DEFAULT_PORT = 47910;
    public static final int FLAG_KEY = 1;
    public static final int FLAG_CONFIG = 2;
    public static final int MAX_FRAME = 4_000_000;

    private Protocol() {}

    public static final class Header {
        public final int width;
        public final int height;
        public final int fps;
        public final int bitrate;

        public Header(int width, int height, int fps, int bitrate) {
            this.width = width;
            this.height = height;
            this.fps = fps;
            this.bitrate = bitrate;
        }
    }

    public static final class Frame {
        public final byte[] data;
        public final int flags;
        public final long pts;

        public Frame(byte[] data, int flags, long pts) {
            this.data = data;
            this.flags = flags;
            this.pts = pts;
        }
    }

    public static void writeHeader(DataOutputStream out, int width, int height, int fps, int bitrate)
            throws IOException {
        out.write(MAGIC);
        out.writeInt(width);
        out.writeInt(height);
        out.writeInt(fps);
        out.writeInt(bitrate);
        out.flush();
    }

    public static void writeFrame(DataOutputStream out, byte[] data, int flags, long pts) throws IOException {
        out.writeInt(data.length);
        out.writeInt(flags);
        out.writeLong(pts);
        out.write(data);
        out.flush();
    }

    public static Header readHeader(DataInputStream in) throws IOException {
        byte[] magic = new byte[MAGIC.length];
        in.readFully(magic);
        for (int i = 0; i < MAGIC.length; i++) {
            if (magic[i] != MAGIC[i]) {
                throw new IOException("señal no reconocida");
            }
        }
        int width = in.readInt();
        int height = in.readInt();
        int fps = in.readInt();
        int bitrate = in.readInt();
        if (width < 16 || height < 16 || width > 4096 || height > 4096) {
            throw new IOException("resolución inválida");
        }
        return new Header(width, height, fps, bitrate);
    }

    public static Frame readFrame(DataInputStream in) throws IOException {
        int length;
        try {
            length = in.readInt();
        } catch (EOFException end) {
            return null;
        }
        if (length <= 0 || length > MAX_FRAME) {
            throw new IOException("frame inválido");
        }
        int flags = in.readInt();
        long pts = in.readLong();
        byte[] data = new byte[length];
        in.readFully(data);
        return new Frame(data, flags, pts);
    }

    /** SPS+PPS (NAL 7 y 8) con sus start codes, para configurar el decoder. */
    public static byte[] extractCsd(byte[] data) {
        if (data == null || data.length < 5) return null;
        int sps = -1;
        int pps = -1;
        int count = data.length - 4;
        for (int i = 0; i < count; i++) {
            int start = startCode(data, i);
            if (start < 0) continue;
            int type = data[start] & 0x1f;
            if (type == 7 && sps < 0) sps = i;
            if (type == 8 && pps < 0) pps = i;
        }
        if (sps < 0) return null;
        int end = data.length;
        int from = sps;
        int scan = Math.max(sps, pps);
        for (int i = scan + 3; i < count; i++) {
            int start = startCode(data, i);
            if (start < 0) continue;
            int type = data[start] & 0x1f;
            if (type != 7 && type != 8) {
                end = i;
                break;
            }
        }
        int length = end - from;
        if (length <= 0) return null;
        byte[] csd = new byte[length];
        System.arraycopy(data, from, csd, 0, length);
        return csd;
    }

    private static int startCode(byte[] data, int i) {
        if (i + 3 >= data.length) return -1;
        if (data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 0 && data[i + 3] == 1 && i + 4 < data.length) {
            return i + 4;
        }
        if (data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1 && i + 3 < data.length) return i + 3;
        return -1;
    }
}
