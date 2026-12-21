package com.espejotv.mirror;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;

public final class NetInfo {
    private NetInfo() {}

    public static final class State {
        public boolean wifiOn;
        public boolean vpn;
        public String ssid = "";
        public int frequencyMhz;
        public int rssi;
        public final ArrayList<String> ipv4 = new ArrayList<String>();
    }

    public static State read(Context context) {
        State state = new State();
        WifiManager wifi = (WifiManager) context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (wifi != null) {
            state.wifiOn = wifi.isWifiEnabled();
            try {
                WifiInfo info = wifi.getConnectionInfo();
                if (info != null) {
                    String ssid = info.getSSID();
                    if (ssid != null) {
                        ssid = ssid.replace("\"", "");
                        if (!"<unknown ssid>".equals(ssid) && !"0x".equals(ssid) && ssid.length() > 0) {
                            state.ssid = ssid;
                        }
                    }
                    state.frequencyMhz = info.getFrequency();
                    state.rssi = info.getRssi();
                }
            } catch (SecurityException ignored) {
            }
        }
        ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm != null && Build.VERSION.SDK_INT >= 23) {
            Network network = cm.getActiveNetwork();
            if (network != null) {
                NetworkCapabilities caps = cm.getNetworkCapabilities(network);
                if (caps != null) {
                    state.vpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN);
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) state.wifiOn = true;
                }
            }
        }
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            if (interfaces != null) {
                for (NetworkInterface nif : Collections.list(interfaces)) {
                    if (!nif.isUp() || nif.isLoopback()) continue;
                    Enumeration<InetAddress> addresses = nif.getInetAddresses();
                    while (addresses.hasMoreElements()) {
                        InetAddress address = addresses.nextElement();
                        if (address instanceof Inet4Address && !address.isLoopbackAddress()) {
                            String host = address.getHostAddress();
                            if (host != null && state.ipv4.indexOf(host) < 0) state.ipv4.add(host);
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return state;
    }
}
