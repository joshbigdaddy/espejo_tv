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
import java.util.Locale;

/** Lista HLS de segmentos MPEG-TS cortos para que un televisor Cast la reproduzca. */
public final class HlsLive {
    private static final class Segment {
        final int id;
        final byte[] data;
        final double seconds;

        Segment(int id, byte[] data, double seconds) {
            this.id = id;
            this.data = data;
            this.seconds = seconds;
        }
    }

    private final ArrayList<Segment> segments = new ArrayList<Segment>();
    private final ByteArrayOutputStream current = new ByteArrayOutputStream();
    private ServerSocket server;
    private volatile boolean alive;
    private int nextId = 1;
    private long segmentStartUs;
    private int ccVideo;
    private int ccPat;
    private int ccPmt;
    private int port;

    public int start() throws IOException {
        server = new ServerSocket();
        server.setReuseAddress(true);
        server.bind(new InetSocketAddress(47912));
        port = server.getLocalPort();
        alive = true;
        Thread accept = new Thread(new Runnable() {
            @Override public void run() { acceptLoop(); }
        }, "espejo-hls");
        accept.start();
        return port;
    }

    public int port() {
        return port;
    }

    public int segmentsReady() {
        synchronized (segments) {
            return segments.size();
        }
    }

    public void close() {
        alive = false;
        rotate(0);
        if (server != null) {
            try {
                server.close();
            } catch (Exception ignored) {
            }
        }
    }

    public void write(byte[] annexb, long ptsUs, boolean key) throws IOException {
        if (current.size() == 0) {
            emitPsi();
            segmentStartUs = ptsUs;
        } else if (key && ptsUs - segmentStartUs > 700_000) {
            rotate(ptsUs);
            emitPsi();
            segmentStartUs = ptsUs;
        }
        long pts = ptsUs * 9L / 100L;
        byte[] pes = pes(annexb, pts);
        int offset = 0;
        boolean start = true;
        while (offset < pes.length) {
            int payload = 184;
            if (start && key) payload = 176;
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
            if (start && key) {
                ts[3] = (byte) (0x30 | (ccVideo & 0x0f));
                ts[4] = (byte) (adapt - 1);
                ts[5] = 0x10;
                writePcr(ts, 6, pts);
                for (int i = 0; i < adapt - 8; i++) ts[12 + i] = (byte) 0xFF;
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
            current.write(ts);
            offset += take;
            start = false;
        }
    }

    private void rotate(long ptsUs) {
        if (current.size() == 0) return;
        double seconds = ptsUs > segmentStartUs ? (ptsUs - segmentStartUs) / 1_000_000.0 : 0.8;
        if (seconds < 0.2) seconds = 0.2;
        if (seconds > 2.5) seconds = 2.5;
        synchronized (segments) {
            segments.add(new Segment(nextId++, current.toByteArray(), seconds));
            while (segments.size() > 6) segments.remove(0);
        }
        current.reset();
    }

    private void acceptLoop() {
        while (alive) {
            try {
                Socket client = server.accept();
                client.setTcpNoDelay(true);
                serve(client);
            } catch (Exception error) {
                if (!alive) return;
            }
        }
    }

    private void serve(Socket client) {
        try {
            InputStream in = client.getInputStream();
            StringBuilder head = new StringBuilder();
            int matched = 0;
            String end = "\r\n\r\n";
            while (matched < 4 && head.length() < 4000) {
                int b = in.read();
                if (b < 0) return;
                head.append((char) b);
                if (b == end.charAt(matched)) matched++;
                else matched = b == '\r' ? 1 : 0;
            }
            String request = head.toString();
            String path = "/";
            int space = request.indexOf(' ');
            if (space > 0) {
                int next = request.indexOf(' ', space + 1);
                if (next > space) path = request.substring(space + 1, next);
            }
            int query = path.indexOf('?');
            if (query >= 0) path = path.substring(0, query);
            byte[] body;
            String type;
            if (path.endsWith(".m3u8") || "/".equals(path)) {
                body = playlist().getBytes(StandardCharsets.UTF_8);
                type = "application/vnd.apple.mpegurl";
            } else if (path.startsWith("/seg") && path.endsWith(".ts")) {
                int id = 0;
                try {
                    id = Integer.parseInt(path.substring(4, path.length() - 3));
                } catch (Exception ignored) {
                }
                body = segment(id);
                type = "video/mp2t";
                if (body == null) {
                    writeResponse(client, 404, "text/plain", "no".getBytes(StandardCharsets.US_ASCII));
                    return;
                }
            } else {
                writeResponse(client, 404, "text/plain", "no".getBytes(StandardCharsets.US_ASCII));
                return;
            }
            writeResponse(client, 200, type, body);
        } catch (Exception ignored) {
        } finally {
            try {
                client.close();
            } catch (Exception ignored) {
            }
        }
    }

    private String playlist() {
        StringBuilder out = new StringBuilder();
        out.append("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:2\n#EXT-X-INDEPENDENT-SEGMENTS\n");
        synchronized (segments) {
            if (segments.isEmpty()) {
                out.append("#EXT-X-MEDIA-SEQUENCE:0\n");
                return out.toString();
            }
            int from = Math.max(0, segments.size() - 3);
            out.append("#EXT-X-MEDIA-SEQUENCE:").append(segments.get(from).id).append('\n');
            for (int i = from; i < segments.size(); i++) {
                Segment segment = segments.get(i);
                out.append("#EXTINF:").append(String.format(Locale.US, "%.3f", segment.seconds)).append(",\n");
                out.append("seg").append(segment.id).append(".ts\n");
            }
        }
        return out.toString();
    }

    private byte[] segment(int id) {
        synchronized (segments) {
            for (int i = 0; i < segments.size(); i++) {
                if (segments.get(i).id == id) return segments.get(i).data;
            }
        }
        return null;
    }

    private static void writeResponse(Socket client, int code, String type, byte[] body) throws IOException {
        String head = "HTTP/1.1 " + code + (code == 200 ? " OK" : " Not Found") + "\r\n"
                + "Content-Type: " + type + "\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Access-Control-Allow-Origin: *\r\n"
                + "transferMode.dlna.org: Streaming\r\n"
                + "contentFeatures.dlna.org: DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000\r\n"
                + "Cache-Control: no-cache\r\n"
                + "Connection: close\r\n\r\n";
        OutputStream out = client.getOutputStream();
        out.write(head.getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
    }

    private void emitPsi() throws IOException {
        current.write(psi(0x0000, pat(), ccPat));
        ccPat = (ccPat + 1) & 0x0f;
        current.write(psi(0x1000, pmt(), ccPmt));
        ccPmt = (ccPmt + 1) & 0x0f;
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
