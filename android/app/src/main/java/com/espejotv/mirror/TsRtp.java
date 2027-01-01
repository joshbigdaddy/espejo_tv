package com.espejotv.mirror;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;

/** H.264 empaquetado en MPEG-TS y RTP, como exige Miracast. Sin cola. */
public final class TsRtp {
    private final DatagramSocket socket;
    private final InetAddress target;
    private final int port;
    private int seq;
    private int ccVideo;
    private int ccPat;
    private int ccPmt;
    private int packetsSincePsi;
    private final byte[] rtp = new byte[12 + 7 * 188];
    private int rtpFill;

    public TsRtp(DatagramSocket socket, InetAddress target, int port) {
        this.socket = socket;
        this.target = target;
        this.port = port;
    }

    public void send(byte[] annexb, long ptsUs, boolean key) throws IOException {
        if (packetsSincePsi == 0 || key) {
            emitPsi();
        }
        long pts = ptsUs * 9L / 100L;
        byte[] pes = pes(annexb, pts);
        int offset = 0;
        boolean start = true;
        while (offset < pes.length) {
            int payload = 184;
            boolean pcr = start && key;
            if (pcr) payload = 184 - 8;
            int take = Math.min(payload, pes.length - offset);
            int adapt = 188 - 4 - take;
            if (adapt == 1) {
                take--;
                adapt = 2;
            }
            byte[] ts = new byte[188];
            ts[0] = 0x47;
            ts[1] = (byte) ((start ? 0x40 : 0x00) | 0x10);
            ts[2] = 0x11;
            if (pcr) {
                ts[3] = (byte) (0x30 | (ccVideo & 0x0f));
                ts[4] = (byte) (adapt - 1);
                ts[5] = 0x10;
                writePcr(ts, 6, pts);
                int stuff = adapt - 8;
                for (int i = 0; i < stuff; i++) ts[6 + 6 + i] = (byte) 0xFF;
                System.arraycopy(pes, offset, ts, 4 + adapt, take);
            } else if (adapt > 0) {
                ts[3] = (byte) (0x30 | (ccVideo & 0x0f));
                ts[4] = (byte) (adapt - 1);
                ts[5] = 0x00;
                for (int i = 0; i < adapt - 2; i++) ts[6 + i] = (byte) 0xFF;
                System.arraycopy(pes, offset, ts, 4 + adapt, take);
            } else {
                ts[3] = (byte) (0x10 | (ccVideo & 0x0f));
                System.arraycopy(pes, offset, ts, 4, take);
            }
            ccVideo = (ccVideo + 1) & 0x0f;
            push(ts);
            offset += take;
            start = false;
            packetsSincePsi++;
            if (packetsSincePsi > 40) {
                emitPsi();
                packetsSincePsi = 1;
            }
        }
        stamp = pts;
        flush(true);
    }

    private void emitPsi() throws IOException {
        push(psi(0x0000, pat(), ccPat));
        ccPat = (ccPat + 1) & 0x0f;
        push(psi(0x1000, pmt(), ccPmt));
        ccPmt = (ccPmt + 1) & 0x0f;
    }

    private long stamp;

    private void push(byte[] ts) throws IOException {
        if (rtpFill == 0) {
            rtp[0] = (byte) 0x80;
            rtp[1] = 33;
            rtp[8] = 0x45;
            rtp[9] = 0x53;
            rtp[10] = 0x50;
            rtp[11] = 0x45;
        }
        System.arraycopy(ts, 0, rtp, 12 + rtpFill, 188);
        rtpFill += 188;
        if (rtpFill == 7 * 188) flush(false);
    }

    private void flush(boolean marker) throws IOException {
        if (rtpFill == 0) return;
        if (!marker && rtpFill < 7 * 188) return;
        if (marker) rtp[1] = (byte) (33 | 0x80);
        int ts = (int) stamp;
        rtp[4] = (byte) ((ts >> 24) & 0xff);
        rtp[5] = (byte) ((ts >> 16) & 0xff);
        rtp[6] = (byte) ((ts >> 8) & 0xff);
        rtp[7] = (byte) (ts & 0xff);
        rtp[2] = (byte) ((seq >> 8) & 0xff);
        rtp[3] = (byte) (seq & 0xff);
        seq = (seq + 1) & 0xffff;
        DatagramPacket packet = new DatagramPacket(rtp, 12 + rtpFill, target, port);
        socket.send(packet);
        rtpFill = 0;
    }

    private static byte[] psi(int pid, byte[] section, int cc) {
        byte[] ts = new byte[188];
        ts[0] = 0x47;
        ts[1] = (byte) (0x40 | ((pid >> 8) & 0x1f));
        ts[2] = (byte) pid;
        ts[3] = (byte) (0x10 | (cc & 0x0f));
        ts[4] = 0x00;
        int copy = Math.min(section.length, 183);
        System.arraycopy(section, 0, ts, 5, copy);
        for (int i = 5 + copy; i < 188; i++) ts[i] = (byte) 0xFF;
        return ts;
    }

    private static byte[] pat() {
        byte[] s = new byte[] {
                0x00, (byte) 0xB0, 0x0D, 0x00, 0x01, (byte) 0xC1, 0x00, 0x00,
                0x00, 0x01, (byte) 0xF0, 0x00, 0x00, 0x00, 0x00, 0x00
        };
        int crc = crc32(s, 0, 12);
        s[12] = (byte) ((crc >> 24) & 0xff);
        s[13] = (byte) ((crc >> 16) & 0xff);
        s[14] = (byte) ((crc >> 8) & 0xff);
        s[15] = (byte) (crc & 0xff);
        return s;
    }

    private static byte[] pmt() {
        byte[] s = new byte[] {
                0x02, (byte) 0xB0, 0x12, 0x00, 0x01, (byte) 0xC1, 0x00, 0x00,
                (byte) 0xF0, 0x11, (byte) 0xF0, 0x00,
                0x1B, (byte) 0xF0, 0x11, (byte) 0xF0, 0x00,
                0x00, 0x00, 0x00, 0x00
        };
        int crc = crc32(s, 0, 17);
        s[17] = (byte) ((crc >> 24) & 0xff);
        s[18] = (byte) ((crc >> 16) & 0xff);
        s[19] = (byte) ((crc >> 8) & 0xff);
        s[20] = (byte) (crc & 0xff);
        return s;
    }

    private static byte[] pes(byte[] data, long pts) {
        byte[] out = new byte[14 + data.length];
        out[0] = 0;
        out[1] = 0;
        out[2] = 1;
        out[3] = (byte) 0xE0;
        out[4] = 0;
        out[5] = 0;
        out[6] = (byte) 0x80;
        out[7] = (byte) 0x80;
        out[8] = 5;
        long v = pts & 0x1ffffffffL;
        out[9] = (byte) (0x20 | ((v >> 29) & 0x0e) | 1);
        out[10] = (byte) ((v >> 22) & 0xff);
        out[11] = (byte) (((v >> 14) & 0xfe) | 1);
        out[12] = (byte) ((v >> 7) & 0xff);
        out[13] = (byte) (((v << 1) & 0xfe) | 1);
        System.arraycopy(data, 0, out, 14, data.length);
        return out;
    }

    private static void writePcr(byte[] ts, int at, long pts) {
        long pcr = pts * 300L;
        ts[at] = (byte) ((pcr >> 25) & 0xff);
        ts[at + 1] = (byte) ((pcr >> 17) & 0xff);
        ts[at + 2] = (byte) ((pcr >> 9) & 0xff);
        ts[at + 3] = (byte) ((pcr >> 1) & 0xff);
        ts[at + 4] = (byte) (((pcr & 1) << 7) | 0x7e);
        ts[at + 5] = 0;
    }

    private static int crc32(byte[] data, int off, int len) {
        int crc = 0xFFFFFFFF;
        for (int i = 0; i < len; i++) {
            crc ^= (data[off + i] & 0xff) << 24;
            for (int b = 0; b < 8; b++) {
                if ((crc & 0x80000000) != 0) crc = (crc << 1) ^ 0x04C11DB7;
                else crc <<= 1;
            }
        }
        return crc;
    }
}
