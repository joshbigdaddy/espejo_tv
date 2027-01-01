package com.espejotv.mirror;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.List;

/** Abre un TCP por la Wi-Fi de la LAN, nunca por el enlace Wi-Fi Direct ni por la VPN. */
public final class LanRoute {
    private LanRoute() {}

    public static Socket open(Context context, String host, int port, int timeoutMs) throws IOException {
        InetAddress address = literal(host);
        IOException boundFailure = null;
        Network match = networkFor(context, host);
        if (match != null) {
            Socket socket = new Socket();
            try {
                match.bindSocket(socket);
                socket.setTcpNoDelay(true);
                socket.connect(new InetSocketAddress(address, port), timeoutMs);
                return socket;
            } catch (IOException error) {
                boundFailure = error;
                try {
                    socket.close();
                } catch (Exception ignored) {
                }
            }
        }
        Socket plain = new Socket();
        try {
            plain.setTcpNoDelay(true);
            plain.connect(new InetSocketAddress(address, port), timeoutMs);
            return plain;
        } catch (IOException error) {
            try {
                plain.close();
            } catch (Exception ignored) {
            }
            if (boundFailure != null) throw boundFailure;
            throw error;
        }
    }

    private static InetAddress literal(String host) throws IOException {
        String[] parts = host.split("\\.");
        if (parts.length == 4) {
            try {
                byte[] raw = new byte[] {
                        (byte) Integer.parseInt(parts[0]),
                        (byte) Integer.parseInt(parts[1]),
                        (byte) Integer.parseInt(parts[2]),
                        (byte) Integer.parseInt(parts[3])
                };
                boolean numeric = true;
                for (int i = 0; i < 4; i++) {
                    int n = Integer.parseInt(parts[i]);
                    if (n < 0 || n > 255) numeric = false;
                }
                if (numeric) return InetAddress.getByAddress(raw);
            } catch (Exception ignored) {
            }
        }
        return InetAddress.getByName(host);
    }

    public static Network networkFor(Context context, String host) {
        ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) return null;
        byte[] dest = ipv4(host);
        Network fallback = null;
        Network[] networks = cm.getAllNetworks();
        for (int i = 0; i < networks.length; i++) {
            Network network = networks[i];
            NetworkCapabilities caps = cm.getNetworkCapabilities(network);
            LinkProperties links = cm.getLinkProperties(network);
            if (caps == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue;
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue;
            String iface = links == null || links.getInterfaceName() == null ? "" : links.getInterfaceName();
            if (iface.contains("p2p")) continue;
            if (links != null && dest != null && covers(links, dest)) return network;
            if (fallback == null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                fallback = network;
            }
        }
        return fallback;
    }

    private static boolean covers(LinkProperties links, byte[] dest) {
        List<LinkAddress> addresses = links.getLinkAddresses();
        for (int i = 0; i < addresses.size(); i++) {
            LinkAddress link = addresses.get(i);
            if (!(link.getAddress() instanceof Inet4Address)) continue;
            byte[] local = link.getAddress().getAddress();
            int prefix = link.getPrefixLength();
            if (prefix < 8) prefix = 24;
            if (same(local, dest, prefix)) return true;
        }
        return false;
    }

    private static boolean same(byte[] a, byte[] b, int prefix) {
        int bits = prefix;
        for (int i = 0; i < 4 && bits > 0; i++) {
            int mask = bits >= 8 ? 0xff : (0xff << (8 - bits)) & 0xff;
            if ((a[i] & mask) != (b[i] & mask)) return false;
            bits -= 8;
        }
        return true;
    }

    private static byte[] ipv4(String host) {
        try {
            InetAddress address = InetAddress.getByName(host);
            if (!(address instanceof Inet4Address)) return null;
            return address.getAddress();
        } catch (Exception error) {
            String[] parts = host.split("\\.");
            if (parts.length != 4) return null;
            byte[] raw = new byte[4];
            try {
                for (int i = 0; i < 4; i++) raw[i] = (byte) Integer.parseInt(parts[i]);
            } catch (Exception ignored) {
                return null;
            }
            return raw;
        }
    }
}
