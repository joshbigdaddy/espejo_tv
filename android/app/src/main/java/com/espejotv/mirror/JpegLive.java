package com.espejotv.mirror;

import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;

/** Página Smart View: la tele carga una imagen en vivo del móvil. */
final class JpegLive {
    private static final byte[] BOUNDARY = "\r\n--frame\r\nContent-Type: image/jpeg\r\nContent-Length: ".getBytes(StandardCharsets.US_ASCII);
    private final ArrayList<Socket> clients = new ArrayList<Socket>();
    private ServerSocket server;
    private Thread thread;
    private volatile boolean running;
    private byte[] latest;
    static volatile int requests;
    static volatile String lastClient = "";

    int start() throws java.io.IOException {
        server = new ServerSocket();
        server.setReuseAddress(true);
        server.bind(new InetSocketAddress(InetAddress.getByName("0.0.0.0"), 0));
        running = true;
        requests = 0;
        lastClient = "";
        thread = new Thread(new Runnable() {
            @Override public void run() { acceptLoop(); }
        }, "espejo-smart");
        thread.start();
        return server.getLocalPort();
    }

    int port() {
        return server == null ? 0 : server.getLocalPort();
    }

    void frame(byte[] jpeg) {
        latest = jpeg;
        byte[] head = (jpeg.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
        synchronized (clients) {
            for (int i = clients.size() - 1; i >= 0; i--) {
                Socket socket = clients.get(i);
                try {
                    BufferedOutputStream out = new BufferedOutputStream(socket.getOutputStream());
                    out.write(BOUNDARY);
                    out.write(head);
                    out.write(jpeg);
                    out.flush();
                } catch (Exception error) {
                    clients.remove(i);
                    try {
                        socket.close();
                    } catch (Exception ignored) {
                    }
                }
            }
        }
    }

    void close() {
        running = false;
        try {
            if (server != null) server.close();
        } catch (Exception ignored) {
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

    private void acceptLoop() {
        while (running) {
            try {
                Socket client = server.accept();
                client.setTcpNoDelay(true);
                BufferedReader reader = new BufferedReader(new InputStreamReader(client.getInputStream()));
                String request = reader.readLine();
                String line;
                while ((line = reader.readLine()) != null && line.length() > 0) {
                }
                boolean frame = request != null && request.contains("/frame.jpg");
                boolean stream = request != null && request.contains("/stream");
                requests++;
                String from = client.getInetAddress() == null ? "?" : client.getInetAddress().getHostAddress();
                lastClient = from;
                if (requests <= 4 || !frame) {
                    Diag.log("Smart View pide " + (request == null ? "?" : request) + " desde " + from);
                }
                BufferedOutputStream out = new BufferedOutputStream(client.getOutputStream());
                if (frame) {
                    byte[] pic = latest == null ? new byte[0] : latest;
                    out.write(("HTTP/1.1 200 OK\r\nContent-Type: image/jpeg\r\nCache-Control: no-store\r\nContent-Length: "
                            + pic.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                    if (pic.length > 0) out.write(pic);
                    out.flush();
                    client.close();
                    continue;
                }
                if (!stream) {
                    byte[] html = page().getBytes(StandardCharsets.UTF_8);
                    out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: "
                            + html.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                    out.write(html);
                    out.flush();
                    client.close();
                    continue;
                }
                out.write(("HTTP/1.1 200 OK\r\nCache-Control: no-cache\r\nConnection: close\r\n"
                        + "Content-Type: multipart/x-mixed-replace; boundary=frame\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                byte[] first = latest;
                if (first != null) {
                    byte[] head = (first.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
                    out.write(BOUNDARY);
                    out.write(head);
                    out.write(first);
                }
                out.flush();
                synchronized (clients) {
                    clients.add(client);
                }
            } catch (Exception error) {
                if (running) Diag.log("Smart View HTTP: " + error.getMessage());
            }
        }
    }

    private static String page() {
        return "<!DOCTYPE html><html><head><meta charset=\"utf-8\">"
                + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
                + "<title>Espejo TV</title></head>"
                + "<body style=\"margin:0;background:#000;overflow:hidden\">"
                + "<img id=\"v\" style=\"width:100vw;height:100vh;object-fit:contain;background:#000\">"
                + "<script>function t(){document.getElementById('v').src='/frame.jpg?n='+Date.now();}"
                + "t();setInterval(t,200);</script>"
                + "</body></html>";
    }
}
