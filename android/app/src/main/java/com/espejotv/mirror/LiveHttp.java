package com.espejotv.mirror;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;

/** Sirve la pantalla como MPEG-TS por HTTP para que un televisor DLNA la reproduzca. */
public final class LiveHttp {
    private final ArrayList<OutputStream> clients = new ArrayList<OutputStream>();
    private ServerSocket server;
    private volatile boolean alive;
    private int ccVideo;
    private int ccAudio;
    private int ccPat;
    private int ccPmt;
    private int packetsSincePsi;
    private int port;
    private long lastAudioUs = -1;
    private byte[] silence;
    private final ByteArrayOutputStream gop = new ByteArrayOutputStream();

    public int start() throws IOException {
        server = new ServerSocket();
        server.setReuseAddress(true);
        server.bind(new InetSocketAddress(47911));
        alive = true;
        port = server.getLocalPort();
        SilentAac aac = SilentAac.create();
        silence = aac == null ? null : aac.adts;
        Diag.log(silence == null ? "TS sin audio" : "TS con audio AAC");
        Thread accept = new Thread(new Runnable() {
            @Override public void run() { acceptLoop(); }
        }, "espejo-http");
        accept.start();
        return server.getLocalPort();
    }

    public int port() {
        return port;
    }

    public void close() {
        alive = false;
        if (server != null) {
            try {
                server.close();
            } catch (Exception ignored) {
            }
        }
        synchronized (clients) {
            for (int i = 0; i < clients.size(); i++) {
                try {
                    clients.get(i).close();
                } catch (Exception ignored) {
                }
            }
            clients.clear();
        }
    }

    public boolean hasPicture() {
        synchronized (gop) {
            return gop.size() > 188 * 8;
        }
    }

    public void write(byte[] annexb, long ptsUs, boolean key) throws IOException {
        if (key) {
            synchronized (gop) {
                gop.reset();
            }
        }
        if (packetsSincePsi == 0 || key) emitPsi();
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
        if (silence != null && (lastAudioUs < 0 || ptsUs - lastAudioUs >= 21_000)) {
            emitAudio(pts);
            lastAudioUs = ptsUs;
        }
    }

    private void emitAudio(long pts) throws IOException {
        byte[] pes = audioPes(silence, pts);
        int offset = 0;
        boolean start = true;
        while (offset < pes.length) {
            int take = Math.min(184, pes.length - offset);
            int adapt = 188 - 4 - take;
            if (adapt == 1) {
                take--;
                adapt = 2;
            }
            byte[] ts = new byte[188];
            ts[0] = 0x47;
            ts[1] = (byte) ((start ? 0x40 : 0x00) | 0x10);
            ts[2] = 0x12;
            if (adapt > 0) {
                ts[3] = (byte) (0x30 | (ccAudio & 0x0f));
                ts[4] = (byte) (adapt - 1);
                ts[5] = 0x00;
                for (int i = 0; i < adapt - 2; i++) ts[6 + i] = (byte) 0xFF;
                System.arraycopy(pes, offset, ts, 4 + adapt, take);
            } else {
                ts[3] = (byte) (0x10 | (ccAudio & 0x0f));
                System.arraycopy(pes, offset, ts, 4, take);
            }
            ccAudio = (ccAudio + 1) & 0x0f;
            push(ts);
            offset += take;
            start = false;
        }
    }

    private void acceptLoop() {
        while (alive) {
            try {
                Socket client = server.accept();
                client.setTcpNoDelay(true);
                InputStream in = client.getInputStream();
                OutputStream out = client.getOutputStream();
                String request = readHeaders(in);
                boolean head = request.startsWith("HEAD ");
                Diag.log("Tele pide " + firstLine(request));
                String headers = "HTTP/1.1 200 OK\r\n"
                        + "Content-Type: video/vnd.dlna.mpeg-tts\r\n"
                        + "transferMode.dlna.org: Streaming\r\n"
                        + "contentFeatures.dlna.org: DLNA.ORG_PN=AVC_TS_HD_EU;DLNA.ORG_OP=00;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000\r\n"
                        + "Server: EspejoTV\r\n"
                        + "Accept-Ranges: none\r\n"
                        + "Connection: close\r\n\r\n";
                out.write(headers.getBytes(StandardCharsets.US_ASCII));
                byte[] start;
                synchronized (gop) {
                    start = gop.toByteArray();
                }
                if (!head && start.length > 0) out.write(start);
                out.flush();
                Diag.log((head ? "HEAD" : "GET") + " inicio " + start.length + " bytes");
                if (head) {
                    client.close();
                    continue;
                }
                synchronized (clients) {
                    clients.add(out);
                }
            } catch (Exception error) {
                if (!alive) return;
            }
        }
    }

    private static String readHeaders(InputStream in) throws IOException {
        StringBuilder text = new StringBuilder();
        int matched = 0;
        String end = "\r\n\r\n";
        while (matched < 4 && text.length() < 4000) {
            int b = in.read();
            if (b < 0) break;
            text.append((char) b);
            if (b == end.charAt(matched)) matched++;
            else matched = b == '\r' ? 1 : 0;
        }
        return text.toString();
    }

    private static String firstLine(String request) {
        int cut = request.indexOf('\r');
        if (cut < 0) cut = Math.min(request.length(), 120);
        return request.substring(0, cut);
    }

    private void emitPsi() throws IOException {
        push(psi(0x0000, pat(), ccPat));
        ccPat = (ccPat + 1) & 0x0f;
        push(psi(0x1000, pmt(), ccPmt));
        ccPmt = (ccPmt + 1) & 0x0f;
    }

    private void push(byte[] ts) throws IOException {
        synchronized (gop) {
            if (gop.size() < 1_500_000) gop.write(ts);
        }
        synchronized (clients) {
            for (int i = clients.size() - 1; i >= 0; i--) {
                try {
                    clients.get(i).write(ts);
                    clients.get(i).flush();
                } catch (IOException error) {
                    clients.remove(i);
                }
            }
        }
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
        byte[] s = new byte[26];
        s[0] = 0x02;
        s[1] = (byte) 0xB0;
        s[2] = 0x17;
        s[3] = 0x00;
        s[4] = 0x01;
        s[5] = (byte) 0xC1;
        s[8] = (byte) 0xF0;
        s[9] = 0x11;
        s[10] = (byte) 0xF0;
        s[12] = 0x1B;
        s[13] = (byte) 0xF0;
        s[14] = 0x11;
        s[15] = (byte) 0xF0;
        s[17] = 0x0F;
        s[18] = (byte) 0xF0;
        s[19] = 0x12;
        s[20] = (byte) 0xF0;
        int crc = crc32(s, 0, 22);
        s[22] = (byte) ((crc >> 24) & 0xff);
        s[23] = (byte) ((crc >> 16) & 0xff);
        s[24] = (byte) ((crc >> 8) & 0xff);
        s[25] = (byte) (crc & 0xff);
        return s;
    }

    private static byte[] audioPes(byte[] data, long pts) {
        int length = 8 + data.length;
        byte[] out = new byte[6 + length];
        out[0] = 0;
        out[1] = 0;
        out[2] = 1;
        out[3] = (byte) 0xC0;
        out[4] = (byte) ((length >> 8) & 0xff);
        out[5] = (byte) (length & 0xff);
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
