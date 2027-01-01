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

    public static volatile boolean wantKeyFrame;

    private String sessionId;

    private Deal session(Socket socket, String sinkIp, String localIp) throws IOException {
        socket.setSoTimeout(8000);
        in = socket.getInputStream();
        out = socket.getOutputStream();
        send(request("OPTIONS * RTSP/1.0", "", true));
        String options = readUntilResponse();
        if (!isOk(options)) {
            socket.close();
            throw new IOException("el televisor no respondió a Miracast");
        }
        String ask = "wfd_video_formats\r\nwfd_audio_codecs\r\nwfd_client_rtp_ports\r\nwfd_content_protection\r\n";
        send(request("GET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0", ask, false));
        String params = readUntilResponse();
        if (params == null) {
            socket.close();
            throw new IOException("el televisor cortó la negociación");
        }
        int rtp = rtpPort(params);
        if (rtp <= 0) rtp = 19000;
        String set = videoFormats(params)
                + audioCodecs(params)
                + "wfd_content_protection: none\r\n"
                + "wfd_presentation_URL: rtsp://" + sinkIp + "/wfd1.0/streamid=0 none\r\n"
                + "wfd_client_rtp_ports: RTP/AVP/UDP;unicast " + rtp + " 0 mode=play\r\n";
        send(request("SET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0", set, false));
        String accepted = readUntilResponse();
        String early = triggerOf(accepted);
        if (early != null) {
            reply(accepted);
            if (early.startsWith("TEARDOWN")) {
                socket.close();
                throw new IOException("el televisor canceló Miracast");
            }
            if (early.startsWith("SETUP")) send(setup(sinkIp, rtp));
        } else if (!isOk(accepted)) {
            socket.close();
            throw new IOException("la tele rechazó el formato Miracast");
        } else {
            rememberSession(accepted);
        }
        boolean sentSetup = early != null && early.startsWith("SETUP");
        String setupReply = null;
        long deadline = System.currentTimeMillis() + 12000;
        while (setupReply == null && System.currentTimeMillis() < deadline) {
            socket.setSoTimeout(2500);
            String msg;
            try {
                msg = readMessage();
            } catch (IOException timeout) {
                if (!sentSetup) {
                    send(setup(sinkIp, rtp));
                    sentSetup = true;
                    continue;
                }
                break;
            }
            if (msg == null) break;
            rememberSession(msg);
            if (msg.toLowerCase().indexOf("wfd_idr_request") >= 0) wantKeyFrame = true;
            if (!isRequest(msg)) {
                if (sentSetup) setupReply = msg;
                continue;
            }
            String trigger = triggerOf(msg);
            reply(msg);
            if (trigger != null && trigger.startsWith("TEARDOWN")) {
                socket.close();
                throw new IOException("el televisor canceló Miracast");
            }
            if (trigger != null && trigger.startsWith("PLAY") && sentSetup) {
                send(play(sinkIp));
                readUntilResponse();
                socket.setSoTimeout(1000);
                return new Deal(rtp, socket);
            }
            if (trigger != null && trigger.startsWith("SETUP") && !sentSetup) {
                send(setup(sinkIp, rtp));
                sentSetup = true;
            }
        }
        if (setupReply == null && sentSetup) setupReply = readUntilResponse();
        rememberSession(setupReply);
        int serverPort = serverPort(setupReply);
        if (serverPort > 0) rtp = serverPort;
        send(play(sinkIp));
        String playing = readUntilResponse();
        if (playing != null && playing.indexOf("200") < 0 && isRequest(playing)) {
            reply(playing);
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
            if (msg.toLowerCase().indexOf("wfd_idr_request") >= 0) wantKeyFrame = true;
            reply(msg);
        } else if (upper.startsWith("TEARDOWN")) {
            send("RTSP/1.0 200 OK\r\nCSeq: " + cseqOf(msg) + "\r\n\r\n");
            throw new IOException("el televisor cerró Miracast");
        }
    }

    private String request(String line, String body, boolean require) {
        String extra = require ? "Require: org.wfa.wfd1.0\r\n" : "";
        if (body == null || body.length() == 0) {
            return line + "\r\nCSeq: " + cseq++ + "\r\n" + extra + sessionHeader() + "\r\n";
        }
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        return line + "\r\nCSeq: " + cseq++ + "\r\n" + extra
                + "Content-Type: text/parameters\r\nContent-Length: " + bytes.length + "\r\n"
                + sessionHeader() + "\r\n" + body;
    }

    private String setup(String sinkIp, int rtp) {
        return "SETUP rtsp://" + sinkIp + "/wfd1.0/streamid=0 RTSP/1.0\r\nCSeq: " + cseq++
                + "\r\nTransport: RTP/AVP/UDP;unicast;client_port=" + rtp + "\r\n"
                + sessionHeader() + "\r\n";
    }

    private String play(String sinkIp) {
        return "PLAY rtsp://" + sinkIp + "/wfd1.0/streamid=0 RTSP/1.0\r\nCSeq: " + cseq++
                + "\r\nRequire: org.wfa.wfd1.0\r\n" + sessionHeader() + "\r\n";
    }

    private String sessionHeader() {
        return sessionId == null ? "" : "Session: " + sessionId + "\r\n";
    }

    private void reply(String msg) throws IOException {
        send("RTSP/1.0 200 OK\r\nCSeq: " + cseqOf(msg) + "\r\n" + sessionHeader() + "\r\n");
    }

    private String readUntilResponse() throws IOException {
        for (int i = 0; i < 6; i++) {
            String msg = readMessage();
            if (msg == null) return null;
            rememberSession(msg);
            if (!isRequest(msg)) return msg;
            if (msg.toLowerCase().indexOf("wfd_idr_request") >= 0) wantKeyFrame = true;
            String trigger = triggerOf(msg);
            if (trigger != null) return msg;
            reply(msg);
        }
        return null;
    }

    private void rememberSession(String msg) {
        if (msg == null || sessionId != null) return;
        String lower = msg.toLowerCase();
        int at = lower.indexOf("\nsession:");
        if (at < 0) at = lower.indexOf("\rsession:");
        if (at < 0 && lower.startsWith("session:")) at = 0;
        else if (at >= 0) at++;
        if (at < 0) return;
        int end = msg.indexOf('\n', at);
        if (end < 0) end = msg.length();
        String value = msg.substring(at, end).trim();
        int colon = value.indexOf(':');
        if (colon >= 0) value = value.substring(colon + 1).trim();
        int semi = value.indexOf(';');
        if (semi > 0) value = value.substring(0, semi).trim();
        if (value.length() > 0) sessionId = value;
    }

    private static boolean isRequest(String msg) {
        if (msg == null) return false;
        int line = msg.indexOf('\n');
        String first = (line < 0 ? msg : msg.substring(0, line)).trim().toUpperCase();
        return !first.startsWith("RTSP/");
    }

    private static boolean isOk(String msg) {
        return msg != null && msg.indexOf("200") >= 0;
    }

    private static String triggerOf(String msg) {
        if (msg == null) return null;
        String lower = msg.toLowerCase();
        int at = lower.indexOf("wfd_trigger_method:");
        if (at < 0) return null;
        String rest = msg.substring(at + "wfd_trigger_method:".length()).trim();
        int end = rest.indexOf('\n');
        if (end >= 0) rest = rest.substring(0, end).trim();
        return rest.toUpperCase();
    }

    private static String videoFormats(String params) {
        String line = paramLine(params, "wfd_video_formats");
        int cea = 0x1ffff;
        if (line != null) {
            String[] tokens = line.split("\\s+");
            if (tokens.length >= 5) {
                int parsed = hex(tokens[4]);
                if (parsed > 0) cea = parsed;
            }
        }
        int index = 7;
        int bit = 0x80;
        if ((cea & 0x80) != 0) {
            index = 7;
            bit = 0x80;
        } else if ((cea & 0x20) != 0) {
            index = 5;
            bit = 0x20;
        } else if ((cea & 0x100) != 0) {
            index = 8;
            bit = 0x100;
        } else if ((cea & 0x40) != 0) {
            index = 6;
            bit = 0x40;
        }
        return String.format(java.util.Locale.US,
                "wfd_video_formats: %02x 00 02 02 %08x 00000000 00000000 00 0000 0000 00 none none\r\n",
                index, bit);
    }

    private static String audioCodecs(String params) {
        String line = paramLine(params, "wfd_audio_codecs");
        if (line == null) return "wfd_audio_codecs: LPCM 00000003 00\r\n";
        String lower = line.toLowerCase();
        if (lower.contains("lpcm")) return "wfd_audio_codecs: LPCM 00000003 00\r\n";
        if (lower.contains("aac")) return "wfd_audio_codecs: AAC 00000001 00\r\n";
        if (lower.contains("none")) return "wfd_audio_codecs: none\r\n";
        return "wfd_audio_codecs: LPCM 00000003 00\r\n";
    }

    private static String paramLine(String params, String name) {
        if (params == null) return null;
        String[] lines = params.split("\n");
        String prefix = name.toLowerCase();
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.toLowerCase().startsWith(prefix)) {
                int colon = line.indexOf(':');
                return colon >= 0 ? line.substring(colon + 1).trim() : line;
            }
        }
        return null;
    }

    private static int rtpPort(String params) {
        String line = paramLine(params, "wfd_client_rtp_ports");
        int port = parsePort(line == null ? params : line);
        return port;
    }

    private static int serverPort(String msg) {
        if (msg == null) return -1;
        String lower = msg.toLowerCase();
        int at = lower.indexOf("server_port=");
        if (at < 0) return parsePort(msg);
        return numberAt(msg, at + "server_port=".length());
    }

    private static int hex(String token) {
        try {
            return Integer.parseInt(token, 16);
        } catch (Exception error) {
            return 0;
        }
    }

    private static int numberAt(String msg, int start) {
        int i = start;
        while (i < msg.length() && !isDigit(msg.charAt(i))) i++;
        int from = i;
        while (i < msg.length() && isDigit(msg.charAt(i))) i++;
        if (from == i) return -1;
        try {
            return Integer.parseInt(msg.substring(from, i));
        } catch (NumberFormatException error) {
            return -1;
        }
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
