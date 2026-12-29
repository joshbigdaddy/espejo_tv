package com.espejotv.mirror;

import android.net.Network;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/** Negociación RTSP de Wi-Fi Display (Miracast), mensajes M1–M7. */
public final class WfdRtsp {
    public static final class Deal {
        public final int rtpPort;
        public final Socket socket;

        public Deal(int rtpPort, Socket socket) {
            this.rtpPort = rtpPort;
            this.socket = socket;
        }
    }

    private int cseq = 1;
    private OutputStream out;
    private InputStream in;

    public Deal open(String sinkIp, int port, String localIp) throws IOException {
        IOException last = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                return openOnce(sinkIp, port, localIp);
            } catch (IOException error) {
                last = error;
                try {
                    Thread.sleep(400);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                    throw error;
                }
            }
        }
        if (last != null) throw last;
        throw new IOException("el televisor no respondió a Miracast");
    }

    private Deal openOnce(String sinkIp, int port, String localIp) throws IOException {
        Network network = MiracastFinder.activeNetwork;
        Socket socket = network != null ? network.getSocketFactory().createSocket() : new Socket();
        try {
            socket.setTcpNoDelay(true);
            if (localIp != null) {
                try {
                    socket.bind(new InetSocketAddress(InetAddress.getByName(localIp), 0));
                } catch (IOException ignored) {
                }
            }
            socket.connect(new InetSocketAddress(sinkIp, port), 8000);
            return session(socket, sinkIp, localIp);
        } catch (IOException error) {
            try {
                socket.close();
            } catch (Exception ignored) {
            }
            throw error;
        }
    }

    private Deal session(Socket socket, String sinkIp, String localIp) throws IOException {
        socket.setSoTimeout(8000);
        in = socket.getInputStream();
        out = socket.getOutputStream();
        send("OPTIONS * RTSP/1.0\r\nCSeq: " + cseq++ + "\r\nRequire: org.wfa.wfd1.0\r\n\r\n");
        String options = readMessage();
        if (options == null || options.indexOf("200") < 0 && options.indexOf("RTSP/1.0") < 0) {
            socket.close();
            throw new IOException("el televisor no respondió a Miracast");
        }
        String ask = "wfd_video_formats\r\nwfd_audio_codecs\r\nwfd_client_rtp_ports\r\n";
        send(request("GET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0", ask));
        String params = readMessage();
        if (params == null) {
            socket.close();
            throw new IOException("el televisor cortó la negociación");
        }
        int rtp = parsePort(params);
        if (rtp <= 0) rtp = 19000;
        String set = "wfd_video_formats: 00 00 02 02 0001ffff 00000000 00000000 00 0000 0000 00 none none\r\n"
                + "wfd_audio_codecs: none\r\n"
                + "wfd_presentation_URL: rtsp://" + localIp + "/wfd1.0/streamid=0 none\r\n"
                + "wfd_client_rtp_ports: RTP/AVP/UDP;unicast " + rtp + " 0 mode=play\r\n";
        send(request("SET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0", set));
        long deadline = System.currentTimeMillis() + 6000;
        boolean playing = false;
        while (System.currentTimeMillis() < deadline && !playing) {
            socket.setSoTimeout(1500);
            String msg;
            try {
                msg = readMessage();
            } catch (IOException timeout) {
                send(request("SETUP rtsp://" + sinkIp + "/wfd1.0/streamid=0 RTSP/1.0",
                        "Transport: RTP/AVP/UDP;unicast;client_port=" + rtp + "\r\n"));
                continue;
            }
            if (msg == null) break;
            String upper = msg.length() > 12 ? msg.substring(0, 12).toUpperCase() : msg.toUpperCase();
            if (upper.startsWith("SETUP") || upper.startsWith("PLAY") || upper.startsWith("OPTIONS") || upper.startsWith("GET_PAR")) {
                int theirSeq = cseqOf(msg);
                int theirPort = parsePort(msg);
                if (theirPort > 0) rtp = theirPort;
                String extra = upper.startsWith("SETUP")
                        ? "Transport: RTP/AVP/UDP;unicast;client_port=" + rtp + ";server_port=" + rtp + "\r\n"
                        : "";
                send("RTSP/1.0 200 OK\r\nCSeq: " + theirSeq + "\r\n" + extra + "\r\n");
                if (upper.startsWith("PLAY")) playing = true;
            } else if (msg.indexOf("200") >= 0) {
                send(request("PLAY rtsp://" + sinkIp + "/wfd1.0/streamid=0 RTSP/1.0", ""));
                playing = true;
            }
        }
        socket.setSoTimeout(1000);
        return new Deal(rtp, socket);
    }

    public void keepAlive(Socket socket) throws IOException {
        in = socket.getInputStream();
        out = socket.getOutputStream();
        String msg = readMessage();
        if (msg == null) throw new IOException("el televisor cerró Miracast");
        String upper = msg.length() > 16 ? msg.substring(0, 16).toUpperCase() : msg.toUpperCase();
        if (upper.startsWith("OPTIONS") || upper.startsWith("GET_PARAMETER") || upper.startsWith("SET_PARAMETER")) {
            send("RTSP/1.0 200 OK\r\nCSeq: " + cseqOf(msg) + "\r\n\r\n");
        } else if (upper.startsWith("TEARDOWN")) {
            send("RTSP/1.0 200 OK\r\nCSeq: " + cseqOf(msg) + "\r\n\r\n");
            throw new IOException("el televisor cerró Miracast");
        }
    }

    private String request(String line, String body) {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        return line + "\r\nCSeq: " + cseq++ + "\r\nContent-Type: text/parameters\r\nContent-Length: "
                + bytes.length + "\r\n\r\n" + body;
    }

    private void send(String text) throws IOException {
        out.write(text.getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    private String readMessage() throws IOException {
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        int prev = 0;
        int matched = 0;
        while (true) {
            int b = in.read();
            if (b < 0) return raw.size() == 0 ? null : raw.toString("UTF-8");
            raw.write(b);
            if (b == "\r\n\r\n".charAt(matched)) {
                matched++;
                if (matched == 4) break;
            } else {
                matched = b == '\r' ? 1 : 0;
            }
            prev = b;
        }
        String head = raw.toString("UTF-8");
        int length = contentLength(head);
        if (length <= 0) return head;
        byte[] body = new byte[length];
        int got = 0;
        while (got < length) {
            int n = in.read(body, got, length - got);
            if (n < 0) break;
            got += n;
        }
        return head + new String(body, 0, got, StandardCharsets.UTF_8);
    }

    private static int contentLength(String head) {
        String lower = head.toLowerCase();
        int at = lower.indexOf("content-length:");
        if (at < 0) return 0;
        int end = head.indexOf('\n', at);
        if (end < 0) end = head.length();
        String num = head.substring(at + 15, end).trim();
        try {
            return Integer.parseInt(num);
        } catch (NumberFormatException error) {
            return 0;
        }
    }

    private static int cseqOf(String msg) {
        String lower = msg.toLowerCase();
        int at = lower.indexOf("cseq:");
        if (at < 0) return 1;
        int end = msg.indexOf('\n', at);
        if (end < 0) end = msg.length();
        try {
            return Integer.parseInt(msg.substring(at + 5, end).trim());
        } catch (NumberFormatException error) {
            return 1;
        }
    }

    private static int parsePort(String msg) {
        String lower = msg.toLowerCase();
        int at = lower.indexOf("unicast");
        if (at < 0) at = lower.indexOf("client_port=");
        if (at < 0) return -1;
        int i = at;
        while (i < msg.length() && !isDigit(msg.charAt(i))) i++;
        int start = i;
        while (i < msg.length() && isDigit(msg.charAt(i))) i++;
        if (start == i) return -1;
        try {
            return Integer.parseInt(msg.substring(start, i));
        } catch (NumberFormatException error) {
            return -1;
        }
    }

    private static boolean isDigit(char c) {
        return c >= '0' && c <= '9';
    }
}
