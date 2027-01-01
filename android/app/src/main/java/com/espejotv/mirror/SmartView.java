package com.espejotv.mirror;

import android.content.Context;
import android.util.Base64;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/** Abre el navegador de una Samsung Tizen en la página de espejo. Eso es lo que Smart View puede lanzar por la Wi-Fi. */
final class SmartView {
    private SmartView() {
    }

    static String open(Context context, String host, String pageUrl) throws Exception {
        String info = deviceInfo(host);
        Diag.log("Smart View info " + clip(info, 240));
        String token = context.getSharedPreferences("espejo", Context.MODE_PRIVATE).getString("samsung." + host, "");
        int[] ports = token != null && token.length() > 0 ? new int[] {8002, 8001} : new int[] {8002, 8001};
        Exception last = null;
        for (int i = 0; i < ports.length; i++) {
            try {
                return session(context, host, ports[i], ports[i] == 8002, pageUrl);
            } catch (Exception error) {
                last = error;
                Diag.log("Smart View puerto " + ports[i] + ": " + error.getMessage());
            }
        }
        if (last != null) throw last;
        throw new java.io.IOException("la tele no abrió Smart View");
    }

    private static String deviceInfo(String host) {
        Socket socket = null;
        try {
            socket = new Socket();
            socket.connect(new InetSocketAddress(host, 8001), 2500);
            OutputStream out = socket.getOutputStream();
            out.write(("GET /api/v2/ HTTP/1.1\r\nHost: " + host + ":8001\r\nConnection: close\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            out.flush();
            BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            StringBuilder body = new StringBuilder();
            String line;
            boolean content = false;
            while ((line = reader.readLine()) != null && body.length() < 300) {
                if (!content) {
                    if (line.length() == 0) content = true;
                    continue;
                }
                body.append(line);
            }
            String text = body.toString().replace('\n', ' ');
            return text.length() == 0 ? "sin datos" : text;
        } catch (Exception error) {
            return "no responde en 8001 (" + error.getMessage() + ")";
        } finally {
            if (socket != null) {
                try {
                    socket.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private static String session(Context context, String host, int port, boolean tls, String pageUrl) throws Exception {
        String token = context.getSharedPreferences("espejo", Context.MODE_PRIVATE).getString("samsung." + host, "");
        String name = Base64.encodeToString("Espejo TV".getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
        String path = "/api/v2/channels/samsung.remote.control?name=" + name;
        if (token != null && token.length() > 0) path += "&token=" + token;
        Socket socket = tls ? ssl() : new Socket();
        socket.connect(new InetSocketAddress(host, port), 4000);
        socket.setSoTimeout(8000);
        String key = Base64.encodeToString(random(), Base64.NO_WRAP);
        OutputStream out = socket.getOutputStream();
        String handshake = "GET " + path + " HTTP/1.1\r\n"
                + "Host: " + host + ":" + port + "\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Key: " + key + "\r\n"
                + "Sec-WebSocket-Version: 13\r\n\r\n";
        out.write(handshake.getBytes(StandardCharsets.US_ASCII));
        out.flush();
        InputStream in = socket.getInputStream();
        String status = readHeaders(in);
        if (status == null || !status.contains("101")) {
            socket.close();
            throw new java.io.IOException("la tele no aceptó el canal (" + status + ")");
        }
        String first = readUntilReady(socket, in);
        Diag.log("Smart View canal: " + clip(first, 300));
        if (first != null && first.contains("\"token\"")) {
            String found = tokenOf(first);
            if (found != null) {
                context.getSharedPreferences("espejo", Context.MODE_PRIVATE).edit().putString("samsung." + host, found).apply();
                Diag.log("Smart View token guardado");
            }
        }
        if (first != null && (first.contains("unauthorized") || first.contains("Forbidden"))) {
            socket.close();
            throw new java.io.IOException("la tele bloqueó el móvil. Pulsa Permitir en la Samsung.");
        }
        if (first == null || !first.contains("ms.channel.connect")) {
            Diag.log("Smart View espero a que la tele confirme el canal");
            String later = drain(socket, in, 8000);
            if (later.length() > 0) {
                Diag.log("Smart View canal listo: " + clip(later, 350));
                first = (first == null ? "" : first) + later;
            }
        }
        if (first != null && first.contains("\"token\"")) {
            String found = tokenOf(first);
            if (found != null) {
                context.getSharedPreferences("espejo", Context.MODE_PRIVATE).edit().putString("samsung." + host, found).apply();
                Diag.log("Smart View token guardado");
            }
        }
        String payload = launch("org.tizen.browser", "NATIVE_LAUNCH", pageUrl, false);
        Diag.log("Smart View cierro el navegador anterior y mando la página");
        sendText(out, "{\"method\":\"ms.channel.emit\",\"params\":{\"event\":\"ed.apps.close\",\"to\":\"host\",\"data\":{\"appId\":\"org.tizen.browser\"}}}");
        String closed = drain(socket, in, 700);
        if (closed.length() > 0) Diag.log("Smart View cierre: " + clip(closed, 200));
        Diag.log("Smart View envío la página " + clip(payload, 240));
        sendText(out, payload);
        long until = System.currentTimeMillis() + 8000;
        while (System.currentTimeMillis() < until && JpegLive.requests == 0) {
            String more = drain(socket, in, 1000);
            if (more.length() > 0) Diag.log("Smart View respuesta: " + clip(more, 300));
        }
        if (JpegLive.requests == 0) {
            Diag.log("Smart View la tele no pidió la página. Reintento con enlace directo");
            sendText(out, launch("org.tizen.browser", "DEEP_LINK", pageUrl, false));
            until = System.currentTimeMillis() + 5000;
            while (System.currentTimeMillis() < until && JpegLive.requests == 0) {
                String more = drain(socket, in, 1000);
                if (more.length() > 0) Diag.log("Smart View respuesta 2: " + clip(more, 300));
            }
        }
        socket.close();
        if (JpegLive.requests == 0) {
            return "El navegador se abrió, pero no pidió " + pageUrl + ". La tele no cargó esa dirección.";
        }
        return "La tele está viendo " + pageUrl;
    }

    private static String launch(String appId, String action, String pageUrl, boolean dataAsText) {
        String data = "{\"appId\":\"" + appId + "\",\"action_type\":\"" + action + "\",\"metaTag\":\"" + pageUrl + "\"}";
        if (dataAsText) {
            data = "\"" + data.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
        }
        return "{\"method\":\"ms.channel.emit\",\"params\":{\"event\":\"ed.apps.launch\",\"to\":\"host\",\"data\":" + data + "}}";
    }

    private static String restLaunch(String host, String appId, String pageUrl) {
        Socket socket = null;
        try {
            socket = new Socket();
            socket.connect(new InetSocketAddress(host, 8001), 2500);
            socket.setSoTimeout(2500);
            String body = "{\"metaTag\":\"" + pageUrl + "\"}";
            String request = "POST /api/v2/applications/" + appId + " HTTP/1.1\r\n"
                    + "Host: " + host + ":8001\r\n"
                    + "Content-Type: application/json\r\n"
                    + "Content-Length: " + body.length() + "\r\n"
                    + "Connection: close\r\n\r\n" + body;
            socket.getOutputStream().write(request.getBytes(StandardCharsets.UTF_8));
            socket.getOutputStream().flush();
            BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            String status = reader.readLine();
            StringBuilder rest = new StringBuilder(status == null ? "sin estado" : status);
            String line;
            int n = 0;
            boolean content = false;
            while ((line = reader.readLine()) != null && n < 4) {
                if (!content) {
                    if (line.length() == 0) content = true;
                    continue;
                }
                rest.append(' ').append(line);
                n++;
            }
            return rest.toString();
        } catch (Exception error) {
            return error.getClass().getSimpleName() + " " + error.getMessage();
        } finally {
            if (socket != null) {
                try {
                    socket.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private static String readUntilReady(Socket socket, InputStream in) throws Exception {
        socket.setSoTimeout(1000);
        StringBuilder all = new StringBuilder();
        long until = System.currentTimeMillis() + 12000;
        while (System.currentTimeMillis() < until) {
            String frame;
            try {
                frame = readText(in);
            } catch (java.net.SocketTimeoutException end) {
                continue;
            }
            if (frame == null || frame.length() == 0) break;
            if (all.length() > 0) all.append(" | ");
            all.append(frame);
            if (frame.contains("ms.channel.connect") || frame.contains("unauthorized") || frame.contains("Forbidden")) {
                break;
            }
        }
        return all.toString();
    }

    private static String drain(Socket socket, InputStream in, int budgetMs) {
        try {
            socket.setSoTimeout(800);
        } catch (Exception ignored) {
        }
        StringBuilder all = new StringBuilder();
        long until = System.currentTimeMillis() + budgetMs;
        while (System.currentTimeMillis() < until) {
            try {
                String frame = readText(in);
                if (frame == null || frame.length() == 0) break;
                if (all.length() > 0) all.append(" | ");
                all.append(frame);
            } catch (java.net.SocketTimeoutException end) {
                continue;
            } catch (Exception error) {
                if (all.length() == 0) all.append(error.getClass().getSimpleName());
                break;
            }
        }
        return all.toString();
    }

    private static String appId(String json, String word) {
        if (json == null) return null;
        String lower = json.toLowerCase(java.util.Locale.US);
        int at = lower.indexOf(word);
        if (at < 0) return null;
        int id = json.lastIndexOf("\"appId\"", at);
        if (id < 0) id = json.lastIndexOf("\"id\"", at);
        if (id < 0 || id + 80 < at) return null;
        int quote = json.indexOf('"', json.indexOf(':', id) + 1);
        int end = quote < 0 ? -1 : json.indexOf('"', quote + 1);
        if (quote < 0 || end < 0) return null;
        return json.substring(quote + 1, end);
    }

    private static SSLSocket ssl() throws Exception {
        TrustManager[] trust = new TrustManager[] {
                new X509TrustManager() {
                    @Override public void checkClientTrusted(X509Certificate[] chain, String auth) {
                    }
                    @Override public void checkServerTrusted(X509Certificate[] chain, String auth) {
                    }
                    @Override public X509Certificate[] getAcceptedIssuers() {
                        return new X509Certificate[0];
                    }
                }
        };
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, trust, new SecureRandom());
        return (SSLSocket) context.getSocketFactory().createSocket();
    }

    private static byte[] random() {
        byte[] key = new byte[16];
        new SecureRandom().nextBytes(key);
        return key;
    }

    private static String readHeaders(InputStream in) throws Exception {
        StringBuilder line = new StringBuilder();
        String status = null;
        while (true) {
            int value = in.read();
            if (value < 0) break;
            if (value == '\n') {
                String text = line.toString().trim();
                if (status == null) status = text;
                if (text.length() == 0) break;
                line.setLength(0);
            } else if (value != '\r') {
                line.append((char) value);
            }
        }
        return status;
    }

    private static String readText(InputStream in) throws Exception {
        int first = in.read();
        if (first < 0) return "";
        int second = in.read();
        if (second < 0) return "";
        int length = second & 0x7f;
        if (length == 126) {
            length = (in.read() << 8) | in.read();
        } else if (length == 127) {
            for (int i = 0; i < 6; i++) in.read();
            length = (in.read() << 8) | in.read();
        }
        if ((second & 0x80) != 0) {
            byte[] mask = new byte[4];
            readFully(in, mask);
            byte[] data = new byte[length];
            readFully(in, data);
            for (int i = 0; i < data.length; i++) data[i] ^= mask[i % 4];
            return new String(data, StandardCharsets.UTF_8);
        }
        byte[] data = new byte[length];
        readFully(in, data);
        return new String(data, StandardCharsets.UTF_8);
    }

    private static void readFully(InputStream in, byte[] data) throws Exception {
        int got = 0;
        while (got < data.length) {
            int n = in.read(data, got, data.length - got);
            if (n < 0) throw new java.io.IOException("canal cortado");
            got += n;
        }
    }

    private static void sendText(OutputStream out, String text) throws Exception {
        byte[] data = text.getBytes(StandardCharsets.UTF_8);
        byte[] mask = random();
        int length = data.length;
        byte[] header;
        if (length < 126) {
            header = new byte[] {(byte) 0x81, (byte) (0x80 | length)};
        } else {
            header = new byte[] {(byte) 0x81, (byte) 0xFE, (byte) (length >> 8), (byte) length};
        }
        out.write(header);
        out.write(mask);
        for (int i = 0; i < data.length; i++) data[i] ^= mask[i % 4];
        out.write(data);
        out.flush();
    }

    private static String tokenOf(String json) {
        int at = json.indexOf("\"token\"");
        if (at < 0) return null;
        int quote = json.indexOf('"', json.indexOf(':', at) + 1);
        int end = quote < 0 ? -1 : json.indexOf('"', quote + 1);
        if (quote < 0 || end < 0) return null;
        return json.substring(quote + 1, end);
    }

    private static String clip(String text, int max) {
        if (text == null) return "";
        String one = text.replace('\n', ' ');
        return one.length() > max ? one.substring(0, max) : one;
    }
}
