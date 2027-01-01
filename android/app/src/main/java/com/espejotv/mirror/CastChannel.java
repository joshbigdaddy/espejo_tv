package com.espejotv.mirror;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/** Emisor Cast v2 mínimo: abre el receptor de medios y le da una URL en vivo. */
public final class CastChannel {
    private static final String NS_CONN = "urn:x-cast:com.google.cast.tp.connection";
    private static final String NS_HEART = "urn:x-cast:com.google.cast.tp.heartbeat";
    private static final String NS_RECV = "urn:x-cast:com.google.cast.receiver";
    private static final String NS_MEDIA = "urn:x-cast:com.google.cast.media";

    private SSLSocket socket;
    private OutputStream out;
    private volatile boolean alive;
    private final LinkedBlockingQueue<String> inbox = new LinkedBlockingQueue<String>();
    private int requestId = 1;

    public void open(String host, int port, String mediaUrl) throws IOException {
        TrustManager[] trust = new TrustManager[] {
                new X509TrustManager() {
                    public void checkClientTrusted(X509Certificate[] chain, String auth) {}
                    public void checkServerTrusted(X509Certificate[] chain, String auth) {}
                    public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
                }
        };
        try {
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, trust, new SecureRandom());
            SSLSocket created = (SSLSocket) context.getSocketFactory().createSocket();
            created.connect(new InetSocketAddress(host, port > 0 ? port : 8009), 5000);
            created.setSoTimeout(0);
            created.startHandshake();
            socket = created;
        } catch (IOException error) {
            throw error;
        } catch (Exception error) {
            throw new IOException("no pude abrir Cast en " + host);
        }
        alive = true;
        out = socket.getOutputStream();
        final InputStream in = socket.getInputStream();
        Thread reader = new Thread(new Runnable() {
            @Override public void run() { readLoop(in); }
        }, "espejo-cast");
        reader.setDaemon(true);
        reader.start();
        send("sender-0", "receiver-0", NS_CONN, connectJson());
        send("sender-0", "receiver-0", NS_RECV,
                "{\"type\":\"LAUNCH\",\"requestId\":" + requestId++ + ",\"appId\":\"CC1AD845\"}");
        String transport = null;
        String session = null;
        long deadline = System.currentTimeMillis() + 8000;
        while (alive && System.currentTimeMillis() < deadline && transport == null) {
            String json = poll();
            if (json == null) continue;
            answer(json);
            String[] ids = sessionOf(json);
            if (ids != null) {
                session = ids[0];
                transport = ids[1];
            }
        }
        if (transport == null) {
            close();
            throw new IOException("la tele no abrió el receptor Cast");
        }
        send("sender-0", transport, NS_CONN, connectJson());
        String load = "{\"type\":\"LOAD\",\"requestId\":" + requestId++
                + ",\"sessionId\":\"" + escape(session) + "\",\"autoplay\":true,\"currentTime\":0,"
                + "\"media\":{\"contentId\":\"" + escape(mediaUrl) + "\","
                + "\"contentType\":\"application/vnd.apple.mpegurl\",\"streamType\":\"LIVE\","
                + "\"metadata\":{\"metadataType\":0,\"title\":\"Espejo TV\"}}}";
        send("sender-0", transport, NS_MEDIA, load);
        deadline = System.currentTimeMillis() + 6000;
        while (alive && System.currentTimeMillis() < deadline) {
            String json = poll();
            if (json == null) continue;
            answer(json);
            String type = typeOf(json);
            if ("LOAD_FAILED".equals(type) || "INVALID_REQUEST".equals(type) || "ERROR".equals(type)) {
                close();
                throw new IOException("la tele rechazó la imagen por Cast");
            }
            if ("MEDIA_STATUS".equals(type)) return;
        }
    }

    public void close() {
        alive = false;
        if (socket != null) {
            try {
                socket.close();
            } catch (Exception ignored) {
            }
        }
    }

    private void answer(String json) throws IOException {
        if ("PING".equals(typeOf(json))) {
            send("sender-0", "receiver-0", NS_HEART, "{\"type\":\"PONG\"}");
        }
    }

    private String poll() throws IOException {
        try {
            return inbox.poll(400, TimeUnit.MILLISECONDS);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IOException("Cast interrumpido");
        }
    }

    private void readLoop(InputStream in) {
        try {
            while (alive) {
                byte[] head = readExact(in, 4);
                if (head == null) break;
                int length = ((head[0] & 0xff) << 24) | ((head[1] & 0xff) << 16)
                        | ((head[2] & 0xff) << 8) | (head[3] & 0xff);
                if (length <= 0 || length > 1024 * 1024) break;
                byte[] body = readExact(in, length);
                if (body == null) break;
                String json = jsonOf(body);
                if (json != null) inbox.offer(json);
            }
        } catch (Exception ignored) {
        }
        alive = false;
    }

    private void send(String source, String dest, String namespace, String json) throws IOException {
        byte[] frame = frame(source, dest, namespace, json);
        synchronized (this) {
            out.write(frame);
            out.flush();
        }
    }

    private static byte[] frame(String source, String dest, String namespace, String json) throws IOException {
        ByteArrayOutputStream proto = new ByteArrayOutputStream();
        writeVarintField(proto, 1, 0);
        writeStringField(proto, 2, source);
        writeStringField(proto, 3, dest);
        writeStringField(proto, 4, namespace);
        writeVarintField(proto, 5, 0);
        writeStringField(proto, 6, json);
        byte[] body = proto.toByteArray();
        byte[] frame = new byte[4 + body.length];
        frame[0] = (byte) ((body.length >> 24) & 0xff);
        frame[1] = (byte) ((body.length >> 16) & 0xff);
        frame[2] = (byte) ((body.length >> 8) & 0xff);
        frame[3] = (byte) (body.length & 0xff);
        System.arraycopy(body, 0, frame, 4, body.length);
        return frame;
    }

    private static String connectJson() {
        return "{\"type\":\"CONNECT\",\"origin\":{},\"userAgent\":\"EspejoTV\","
                + "\"senderInfo\":{\"sdkType\":2,\"version\":\"1.1\",\"platform\":1,\"connectionType\":1}}";
    }

    private static String[] sessionOf(String json) {
        try {
            JSONObject root = new JSONObject(json);
            JSONObject status = root.optJSONObject("status");
            if (status == null) return null;
            JSONArray apps = status.optJSONArray("applications");
            if (apps == null || apps.length() == 0) return null;
            JSONObject app = apps.getJSONObject(0);
            String transport = app.optString("transportId", "");
            String session = app.optString("sessionId", "");
            if (transport.length() == 0) return null;
            return new String[] {session, transport};
        } catch (Exception error) {
            return null;
        }
    }

    private static String typeOf(String json) {
        try {
            return new JSONObject(json).optString("type", "");
        } catch (Exception error) {
            return "";
        }
    }

    private static String jsonOf(byte[] body) {
        String text = new String(body, StandardCharsets.UTF_8);
        int start = text.indexOf('{');
        int end = text.lastIndexOf('}');
        if (start < 0 || end <= start) return null;
        return text.substring(start, end + 1);
    }

    private static String escape(String text) {
        if (text == null) return "";
        return text.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static byte[] readExact(InputStream in, int length) throws IOException {
        byte[] data = new byte[length];
        int got = 0;
        while (got < length) {
            int n = in.read(data, got, length - got);
            if (n < 0) return null;
            got += n;
        }
        return data;
    }

    private static void writeStringField(ByteArrayOutputStream out, int field, String value) throws IOException {
        byte[] data = value.getBytes(StandardCharsets.UTF_8);
        writeVarint(out, (field << 3) | 2);
        writeVarint(out, data.length);
        out.write(data);
    }

    private static void writeVarintField(ByteArrayOutputStream out, int field, int value) throws IOException {
        writeVarint(out, field << 3);
        writeVarint(out, value);
    }

    private static void writeVarint(ByteArrayOutputStream out, int value) {
        int rest = value;
        while ((rest & ~0x7f) != 0) {
            out.write((rest & 0x7f) | 0x80);
            rest >>>= 7;
        }
        out.write(rest);
    }
}
