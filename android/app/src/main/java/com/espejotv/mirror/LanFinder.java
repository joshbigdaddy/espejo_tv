package com.espejotv.mirror;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Busca en la misma Wi-Fi: receptores Espejo TV (beacon UDP y sondeo del puerto)
 * y televisores DLNA, que es lo que listan las apps de duplicar pantalla.
 */
public final class LanFinder {
    public static final int BEACON_PORT = 47900;

    public static final class Hit {
        public final String name;
        public final String host;
        public final int port;
        public final String kind;
        public final String control;

        public Hit(String name, String host, int port, String kind, String control) {
            this.name = name;
            this.host = host;
            this.port = port;
            this.kind = kind;
            this.control = control;
        }
    }

    public interface Callback {
        void onHit(Hit hit);
        void onStatus(String message);
    }

    private final Context context;
    private final Callback callback;
    private volatile boolean running;
    private Thread worker;
    private WifiManager.MulticastLock multicast;
    private NsdManager nsd;
    private NsdManager.DiscoveryListener castDiscovery;

    public LanFinder(Context context, Callback callback) {
        this.context = context.getApplicationContext();
        this.callback = callback;
    }

    public void start() {
        if (running) return;
        running = true;
        holdMulticast();
        listenCast();
        worker = new Thread(new Runnable() {
            @Override public void run() { loop(); }
        }, "espejo-lan");
        worker.start();
    }

    public void stop() {
        running = false;
        if (worker != null) worker.interrupt();
        worker = null;
        if (nsd != null && castDiscovery != null) {
            try {
                nsd.stopServiceDiscovery(castDiscovery);
            } catch (Exception ignored) {
            }
        }
        castDiscovery = null;
        if (multicast != null && multicast.isHeld()) multicast.release();
        multicast = null;
    }

    private void holdMulticast() {
        try {
            WifiManager wifi = (WifiManager) context.getSystemService(Context.WIFI_SERVICE);
            if (wifi == null) return;
            multicast = wifi.createMulticastLock("espejotv:lan");
            multicast.setReferenceCounted(false);
            multicast.acquire();
        } catch (RuntimeException ignored) {
        }
    }

    private void loop() {
        callback.onStatus("Buscando televisores en esta Wi-Fi…");
        DatagramSocket beacon = null;
        try {
            beacon = new DatagramSocket(null);
            beacon.setReuseAddress(true);
            beacon.setBroadcast(true);
            beacon.bind(new InetSocketAddress(BEACON_PORT));
            beacon.setSoTimeout(700);
        } catch (Exception error) {
            beacon = null;
        }
        HashSet<String> seen = new HashSet<String>();
        long nextProbe = 0;
        long nextSsdp = 0;
        byte[] buf = new byte[512];
        while (running) {
            if (beacon != null) {
                try {
                    DatagramPacket packet = new DatagramPacket(buf, buf.length);
                    beacon.receive(packet);
                    Hit hit = parseBeacon(packet);
                    if (hit != null && seen.add("e:" + hit.host + ":" + hit.port)) callback.onHit(hit);
                } catch (Exception ignored) {
                }
            } else {
                try {
                    Thread.sleep(200);
                } catch (InterruptedException ignored) {
                    break;
                }
            }
            long now = System.currentTimeMillis();
            if (now >= nextProbe) {
                nextProbe = now + 20000;
                probeSubnet(seen);
            }
            if (now >= nextSsdp) {
                nextSsdp = now + 8000;
                discoverSsdp(seen);
            }
        }
        if (beacon != null) beacon.close();
    }

    private Hit parseBeacon(DatagramPacket packet) {
        String text = new String(packet.getData(), packet.getOffset(), packet.getLength(), StandardCharsets.UTF_8);
        if (!text.startsWith("ESPEJO1")) return null;
        String[] lines = text.split("\n");
        int port = Protocol.DEFAULT_PORT;
        String name = "Espejo TV";
        if (lines.length > 1 && lines[1].trim().length() > 0) name = lines[1].trim();
        if (lines.length > 2) {
            try {
                port = Integer.parseInt(lines[2].trim());
            } catch (Exception ignored) {
            }
        }
        String host = packet.getAddress() == null ? "" : packet.getAddress().getHostAddress();
        if (host == null || host.length() == 0) return null;
        if (isOwnAddress(host)) return null;
        return new Hit(name, host, port, "espejo", null);
    }

    private void probeSubnet(HashSet<String> seen) {
        String mine = lanIpv4();
        if (mine == null) return;
        int dot = mine.lastIndexOf('.');
        if (dot < 0) return;
        final String prefix = mine.substring(0, dot + 1);
        final int self;
        try {
            self = Integer.parseInt(mine.substring(dot + 1));
        } catch (Exception error) {
            return;
        }
        ArrayList<Thread> threads = new ArrayList<Thread>();
        for (int host = 1; host <= 254; host++) {
            if (!running) break;
            if (host == self) continue;
            final String ip = prefix + host;
            if (seen.contains("e:" + ip + ":" + Protocol.DEFAULT_PORT)) continue;
            Thread thread = new Thread(new Runnable() {
                @Override public void run() {
                    if (!running) return;
                    Socket socket = new Socket();
                    try {
                        socket.connect(new InetSocketAddress(ip, Protocol.DEFAULT_PORT), 180);
                        if (seen.add("e:" + ip + ":" + Protocol.DEFAULT_PORT)) {
                            callback.onHit(new Hit("Espejo TV", ip, Protocol.DEFAULT_PORT, "espejo", null));
                        }
                    } catch (Exception ignored) {
                    } finally {
                        try {
                            socket.close();
                        } catch (Exception ignored) {
                        }
                    }
                }
            }, "espejo-probe");
            threads.add(thread);
            thread.start();
            if (threads.size() >= 48) {
                joinAll(threads);
                threads.clear();
            }
        }
        joinAll(threads);
    }

    private void discoverSsdp(HashSet<String> seen) {
        String[] searches = new String[] {
                "urn:schemas-upnp-org:device:MediaRenderer:1",
                "urn:dial-multiscreen-org:service:dial:1"
        };
        DatagramSocket socket = null;
        try {
            socket = new DatagramSocket();
            socket.setBroadcast(true);
            socket.setSoTimeout(900);
            for (int i = 0; i < searches.length; i++) {
                String body = "M-SEARCH * HTTP/1.1\r\n"
                        + "HOST: 239.255.255.250:1900\r\n"
                        + "MAN: \"ssdp:discover\"\r\n"
                        + "MX: 1\r\n"
                        + "ST: " + searches[i] + "\r\n\r\n";
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                socket.send(new DatagramPacket(bytes, bytes.length, InetAddress.getByName("239.255.255.250"), 1900));
            }
            long end = System.currentTimeMillis() + 1600;
            byte[] buf = new byte[1500];
            while (running && System.currentTimeMillis() < end) {
                try {
                    DatagramPacket packet = new DatagramPacket(buf, buf.length);
                    socket.receive(packet);
                    String text = new String(packet.getData(), packet.getOffset(), packet.getLength(), StandardCharsets.UTF_8);
                    String location = header(text, "LOCATION");
                    if (location == null || !seen.add("s:" + location)) continue;
                    describe(location, packet.getAddress() == null ? "" : packet.getAddress().getHostAddress());
                } catch (Exception ignored) {
                    break;
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (socket != null) socket.close();
        }
    }

    private void describe(String location, String fallbackHost) {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(location).openConnection();
            connection.setConnectTimeout(1200);
            connection.setReadTimeout(1200);
            connection.setRequestProperty("Connection", "close");
            InputStream in = connection.getInputStream();
            BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            StringBuilder xml = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null && xml.length() < 200_000) xml.append(line).append('\n');
            reader.close();
            String name = tag(xml.toString(), "friendlyName");
            if (name == null || name.length() == 0) name = "Televisor";
            String host = hostOf(location);
            if (host == null) host = fallbackHost;
            String control = controlUrl(location, xml.toString());
            if (host != null && castPort(host)) {
                callback.onHit(new Hit(name, host, 8009, "cast", null));
                return;
            }
            if (control != null) {
                callback.onHit(new Hit(name, host, 0, "dlna", control));
            } else if (host != null && host.length() > 0) {
                callback.onHit(new Hit(name, host, 0, "dial", null));
            }
        } catch (Exception ignored) {
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private static String controlUrl(String location, String xml) {
        int av = xml.toLowerCase(Locale.US).indexOf("avtransport");
        if (av < 0) return null;
        int from = xml.lastIndexOf("<service>", av);
        int to = xml.indexOf("</service>", av);
        if (from < 0 || to < 0) return null;
        String block = xml.substring(from, to);
        String path = tag(block, "controlURL");
        if (path == null) return null;
        if (path.startsWith("http://") || path.startsWith("https://")) return path;
        try {
            URL base = new URL(location);
            if (path.startsWith("/")) return base.getProtocol() + "://" + base.getAuthority() + path;
            String file = base.getPath();
            int slash = file.lastIndexOf('/');
            String dir = slash >= 0 ? file.substring(0, slash + 1) : "/";
            return base.getProtocol() + "://" + base.getAuthority() + dir + path;
        } catch (Exception error) {
            return null;
        }
    }

    private static String tag(String xml, String name) {
        Matcher matcher = Pattern.compile("<" + name + "[^>]*>([^<]+)</" + name + ">", Pattern.CASE_INSENSITIVE).matcher(xml);
        if (!matcher.find()) return null;
        return matcher.group(1).replace("&", "&").replace("<", "<").trim();
    }

    private static String header(String text, String name) {
        String[] lines = text.split("\r\n");
        String prefix = name.toLowerCase(Locale.US);
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            int colon = line.indexOf(':');
            if (colon <= 0) continue;
            if (line.substring(0, colon).trim().toLowerCase(Locale.US).equals(prefix)) {
                return line.substring(colon + 1).trim();
            }
        }
        return null;
    }

    private static String hostOf(String url) {
        try {
            return new URL(url).getHost();
        } catch (Exception error) {
            return null;
        }
    }

    static String lanIpv4() {
        try {
            ArrayList<NetworkInterface> faces = Collections.list(NetworkInterface.getNetworkInterfaces());
            String fallback = null;
            for (int i = 0; i < faces.size(); i++) {
                NetworkInterface nif = faces.get(i);
                if (!nif.isUp() || nif.isLoopback()) continue;
                String name = nif.getName() == null ? "" : nif.getName();
                ArrayList<InetAddress> addrs = Collections.list(nif.getInetAddresses());
                for (int j = 0; j < addrs.size(); j++) {
                    InetAddress addr = addrs.get(j);
                    if (!(addr instanceof Inet4Address) || addr.isLoopbackAddress()) continue;
                    String host = addr.getHostAddress();
                    if (host == null || host.startsWith("169.254.")) continue;
                    if (name.startsWith("p2p") || host.startsWith("192.168.49.")) {
                        if (fallback == null) fallback = host;
                        continue;
                    }
                    return host;
                }
            }
            return fallback;
        } catch (Exception error) {
            return null;
        }
    }

    public boolean isRunning() {
        return running;
    }

    /** Prueba una IP concreta: receptor Espejo o televisor DLNA de esa dirección. */
    public Hit lookup(String host, int preferPort) {
        int[] ports = preferPort > 0 && preferPort != Protocol.DEFAULT_PORT
                ? new int[] {preferPort, Protocol.DEFAULT_PORT, 47911}
                : new int[] {Protocol.DEFAULT_PORT, 47911};
        for (int i = 0; i < ports.length; i++) {
            if (tcpOpen(host, ports[i])) return new Hit("Espejo TV", host, ports[i], "espejo", null);
        }
        if (castPort(host)) return new Hit("Televisor Cast", host, 8009, "cast", null);
        Hit fromSsdp = ssdpUnicast(host);
        if (fromSsdp != null) return fromSsdp;
        String[] urls = new String[] {
                "http://" + host + ":8008/ssdp/device-desc.xml",
                "http://" + host + ":7676/smp_4_",
                "http://" + host + ":7676/smp_2_",
                "http://" + host + ":8080/description.xml",
                "http://" + host + ":49152/description.xml",
                "http://" + host + ":49153/description.xml",
                "http://" + host + ":9197/dmr",
                "http://" + host + ":52323/dmr.xml",
                "http://" + host + ":60000/rootDesc.xml"
        };
        for (int i = 0; i < urls.length; i++) {
            Hit hit = fetch(urls[i], host);
            if (hit != null) return hit;
        }
        return null;
    }

    private boolean tcpOpen(String host, int port) {
        Socket socket = null;
        try {
            socket = LanRoute.open(context, host, port, 1800);
            return true;
        } catch (Exception error) {
            return false;
        } finally {
            if (socket != null) {
                try {
                    socket.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private Hit ssdpUnicast(String host) {
        DatagramSocket socket = null;
        try {
            socket = new DatagramSocket();
            socket.setSoTimeout(900);
            String body = "M-SEARCH * HTTP/1.1\r\n"
                    + "HOST: " + host + ":1900\r\n"
                    + "MAN: \"ssdp:discover\"\r\n"
                    + "MX: 1\r\n"
                    + "ST: urn:schemas-upnp-org:device:MediaRenderer:1\r\n\r\n";
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            socket.send(new DatagramPacket(bytes, bytes.length, InetAddress.getByName(host), 1900));
            byte[] buf = new byte[1500];
            DatagramPacket packet = new DatagramPacket(buf, buf.length);
            socket.receive(packet);
            String text = new String(packet.getData(), packet.getOffset(), packet.getLength(), StandardCharsets.UTF_8);
            String location = header(text, "LOCATION");
            if (location == null) return null;
            return fetch(location, host);
        } catch (Exception error) {
            return null;
        } finally {
            if (socket != null) socket.close();
        }
    }

    private Hit fetch(String location, String fallbackHost) {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(location).openConnection();
            connection.setConnectTimeout(1200);
            connection.setReadTimeout(1200);
            connection.setRequestProperty("Connection", "close");
            InputStream in = connection.getInputStream();
            BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            StringBuilder xml = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null && xml.length() < 200_000) xml.append(line).append('\n');
            reader.close();
            String name = tag(xml.toString(), "friendlyName");
            if (name == null || name.length() == 0) name = "Televisor";
            String found = hostOf(location);
            if (found == null || found.length() == 0) found = fallbackHost;
            String control = controlUrl(location, xml.toString());
            if (found != null && castPort(found)) return new Hit(name, found, 8009, "cast", null);
            if (control != null) return new Hit(name, found, 0, "dlna", control);
            if (xml.toString().toLowerCase(Locale.US).contains("dial")) {
                return new Hit(name, found, 0, "dial", null);
            }
            return null;
        } catch (Exception ignored) {
            return null;
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private void listenCast() {
        try {
            nsd = (NsdManager) context.getSystemService(Context.NSD_SERVICE);
            if (nsd == null) return;
            castDiscovery = new NsdManager.DiscoveryListener() {
                @Override public void onDiscoveryStarted(String serviceType) {}
                @Override public void onDiscoveryStopped(String serviceType) {}
                @Override public void onStartDiscoveryFailed(String serviceType, int errorCode) {}
                @Override public void onStopDiscoveryFailed(String serviceType, int errorCode) {}
                @Override public void onServiceLost(NsdServiceInfo serviceInfo) {}

                @Override public void onServiceFound(NsdServiceInfo serviceInfo) {
                    try {
                        nsd.resolveService(serviceInfo, new NsdManager.ResolveListener() {
                            @Override public void onResolveFailed(NsdServiceInfo info, int errorCode) {}

                            @Override public void onServiceResolved(NsdServiceInfo info) {
                                if (info.getHost() == null) return;
                                String host = info.getHost().getHostAddress();
                                if (host == null || isOwnAddress(host)) return;
                                int port = info.getPort() > 0 ? info.getPort() : 8009;
                                String name = info.getServiceName();
                                if (name == null || name.length() == 0) name = "Televisor Cast";
                                callback.onHit(new Hit(name, host, port, "cast", null));
                            }
                        });
                    } catch (Exception ignored) {
                    }
                }
            };
            nsd.discoverServices("_googlecast._tcp.", NsdManager.PROTOCOL_DNS_SD, castDiscovery);
        } catch (Exception ignored) {
            castDiscovery = null;
        }
    }

    private boolean castPort(String host) {
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(host, 8009), 350);
            return true;
        } catch (Exception error) {
            return false;
        } finally {
            try {
                socket.close();
            } catch (Exception ignored) {
            }
        }
    }

    private static boolean isOwnAddress(String host) {
        String mine = lanIpv4();
        return mine != null && mine.equals(host);
    }

    private static void joinAll(ArrayList<Thread> threads) {
        for (int i = 0; i < threads.size(); i++) {
            try {
                threads.get(i).join(400);
            } catch (InterruptedException ignored) {
                return;
            }
        }
    }
}
