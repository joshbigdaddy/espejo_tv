package com.espejotv.mirror;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.MacAddress;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkInfo;
import android.net.NetworkRequest;
import android.location.LocationManager;
import android.net.wifi.ScanResult;
import android.net.wifi.WifiManager;
import android.net.wifi.WpsInfo;
import android.net.wifi.p2p.WifiP2pConfig;
import android.net.wifi.p2p.WifiP2pDevice;
import android.net.wifi.p2p.WifiP2pDeviceList;
import android.net.wifi.p2p.WifiP2pGroup;
import android.net.wifi.p2p.WifiP2pInfo;
import android.net.wifi.p2p.WifiP2pManager;
import android.net.wifi.p2p.WifiP2pWfdInfo;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import java.io.BufferedReader;
import java.io.FileInputStream;
import java.util.HashMap;
import java.io.InputStreamReader;
import java.net.ConnectException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/** Búsqueda y enlace Miracast por Wi-Fi Direct, sin pasar por Google Cast. */
public final class MiracastFinder {
    public static volatile Network activeNetwork;
    public static volatile String activeLocal;

    public static final class Peer {
        public final String name;
        public final String address;
        public final String detail;
        public final boolean miracast;
        public final int controlPort;

        public Peer(String name, String address, String detail, boolean miracast, int controlPort) {
            this.name = name;
            this.address = address;
            this.detail = detail;
            this.miracast = miracast;
            this.controlPort = controlPort;
        }
    }

    public interface Callback {
        void onStatus(String message);
        void onPeers(ArrayList<Peer> peers);
        void onLinked(String sinkIp, int rtspPort, String localIp);
        void onError(String message);
    }

    private static final class Iface {
        Network network;
        String ip;
    }

    private final Context context;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Callback callback;
    private WifiP2pManager manager;
    private WifiP2pManager.Channel channel;
    private BroadcastReceiver receiver;
    private boolean registered;
    private boolean scanning;
    private boolean connecting;
    private Peer target;
    private boolean showPlain = true;
    private boolean preferFive = true;
    private int linkTries;
    private boolean resolvingLink;
    private int emptyStreak;
    private int discoverFailures;
    private int scanToken;
    private int socialTries;
    private long lastDiscoverMs;
    private long lastReopenMs;
    private long keepLinkUntil;
    private boolean discoveryOn;
    private int scanKind = 2;
    private int freqIndex;
    private long lastPeerSeenMs;
    private boolean exemptTried;
    private boolean dropGroupBeforeScan;
    private long lastWifiScanMs;
    private long lastSwitchMs;
    private int modeSwitches;
    private String retryFrom;
    private static final int[] SOCIAL_FREQS = {2412, 2437, 2462, 5180, 5200, 5220, 5745, 5765};
    private volatile Iface p2pIface;
    private ConnectivityManager.NetworkCallback p2pCallback;
    private final ArrayList<Peer> lastPeers = new ArrayList<Peer>();
    private final ArrayList<Peer> extras = new ArrayList<Peer>();
    private final HashMap<String, String> altMac = new HashMap<String, String>();

    private final Runnable discoverFallback = new Runnable() {
        @Override public void run() {
            if (scanning && !connecting && System.currentTimeMillis() >= keepLinkUntil) discover();
        }
    };

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!scanning) return;
            if (!connecting && System.currentTimeMillis() >= keepLinkUntil) {
                requestPeers();
                harvestDirect();
                maybeSwitchScan();
                if (!discoveryOn) discover();
            }
            main.postDelayed(this, 3000);
        }
    };

    public MiracastFinder(Context context, Callback callback) {
        this.context = context.getApplicationContext();
        this.callback = callback;
    }

    public void setShowPlain(boolean showPlain) {
        this.showPlain = showPlain;
    }

    public void setPreferFive(boolean preferFive) {
        this.preferFive = preferFive;
    }

    public boolean isConnecting() {
        return connecting;
    }

    public boolean holdGroup() {
        return connecting || System.currentTimeMillis() < keepLinkUntil;
    }

    public void poke() {
        rescan();
    }

    public void rescan() {
        if (!scanning || connecting || System.currentTimeMillis() < keepLinkUntil) return;
        requestPeers();
        if (!discoveryOn) discover();
    }

    public void restartScan() {
        rescan();
    }

    public void start() {
        if (manager == null) {
            manager = (WifiP2pManager) context.getSystemService(Context.WIFI_P2P_SERVICE);
        }
        if (manager == null) {
            callback.onError("Este móvil no tiene Wi-Fi Direct. Sin eso no hay búsqueda Miracast.");
            return;
        }
        if (channel == null) {
            channel = manager.initialize(context, Looper.getMainLooper(), new WifiP2pManager.ChannelListener() {
                @Override public void onChannelDisconnected() {
                    channel = null;
                    if (scanning && !connecting) {
                        main.postDelayed(new Runnable() {
                            @Override public void run() {
                                if (scanning) reopenChannel();
                            }
                        }, 600);
                    }
                }
            });
        }
        if (channel == null) {
            callback.onError("Android no abrió el canal Wi-Fi Direct.");
            return;
        }
        register();
        watchP2p();
        main.removeCallbacks(tick);
        main.postDelayed(tick, 2500);
        if (connecting || System.currentTimeMillis() < keepLinkUntil) {
            callback.onStatus("Hay un enlace Miracast en curso. La búsqueda espera a que termine.");
            return;
        }
        if (scanning) {
            restartScan();
            return;
        }
        scanning = true;
        announceAndDiscover();
    }

    private void announceAndDiscover() {
        allowHiddenApis();
        if (!locationOn()) {
            callback.onStatus("La ubicación del móvil está apagada. Android no enseña televisores Miracast hasta que la actives.");
            Diag.log("Ubicación apagada");
        } else {
            callback.onStatus("Buscando Miracast. El Fire TV tiene que estar en modo espejo.");
        }
        try {
            WifiP2pWfdInfo wfd = new WifiP2pWfdInfo();
            wfd.setEnabled(true);
            wfd.setDeviceType(WifiP2pWfdInfo.DEVICE_TYPE_WFD_SOURCE);
            wfd.setSessionAvailable(true);
            wfd.setControlPort(7236);
            wfd.setMaxThroughput(50);
            manager.setWfdInfo(channel, wfd, new WifiP2pManager.ActionListener() {
                @Override public void onSuccess() {
                    Diag.log("Móvil anunciado como fuente Miracast");
                    discover();
                }
                @Override public void onFailure(int reason) {
                    Diag.log("No se pudo anunciar Miracast (" + reason + "). Busco igual.");
                    discover();
                }
            });
        } catch (RuntimeException error) {
            Diag.log("Anuncio Miracast: " + error.getClass().getSimpleName());
            discover();
        }
        main.postDelayed(new Runnable() {
            @Override public void run() {
                if (scanning && !discoveryOn) discover();
            }
        }, 1500);
    }

    private void allowHiddenApis() {
        if (exemptTried) return;
        exemptTried = true;
        try {
            java.lang.reflect.Method forName = Class.class.getDeclaredMethod("forName", String.class);
            java.lang.reflect.Method getDeclaredMethod = Class.class.getDeclaredMethod(
                    "getDeclaredMethod", String.class, Class[].class);
            Class<?> vmRuntime = (Class<?>) forName.invoke(null, "dalvik.system.VMRuntime");
            java.lang.reflect.Method getRuntime = (java.lang.reflect.Method) getDeclaredMethod.invoke(
                    vmRuntime, "getRuntime", null);
            java.lang.reflect.Method setHiddenApiExemptions = (java.lang.reflect.Method) getDeclaredMethod.invoke(
                    vmRuntime, "setHiddenApiExemptions", new Class[] {String[].class});
            Object runtime = getRuntime.invoke(null);
            setHiddenApiExemptions.invoke(runtime, new Object[] {new String[] {"L"}});
        } catch (Throwable ignored) {
        }
    }

    public void stop() {
        scanning = false;
        emptyStreak = 0;
        main.removeCallbacks(tick);
        main.removeCallbacks(discoverFallback);
        if (holdGroup()) return;
        if (manager != null && channel != null) {
            try {
                manager.stopPeerDiscovery(channel, null);
            } catch (Exception ignored) {
            }
        }
        if (!connecting) unregister();
    }

    public void release() {
        scanning = false;
        connecting = false;
        keepLinkUntil = 0;
        stop();
        unregister();
        if (p2pCallback != null) {
            try {
                ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
                if (cm != null) cm.unregisterNetworkCallback(p2pCallback);
            } catch (Exception ignored) {
            }
            p2pCallback = null;
        }
    }

    public void disconnect() {
        connecting = false;
        keepLinkUntil = 0;
        target = null;
        activeNetwork = null;
        activeLocal = null;
        if (manager != null && channel != null) {
            try {
                manager.cancelConnect(channel, null);
            } catch (Exception ignored) {
            }
            try {
                manager.removeGroup(channel, null);
            } catch (Exception ignored) {
            }
        }
    }

    public void prepareShare(Peer peer) {
        if (peer == null) return;
        target = peer;
        connecting = true;
        linkTries = 0;
        resolvingLink = false;
        Diag.log("Compartir pide la IP de " + peer.name + " " + peer.address);
        readLink();
    }

    public void connect(final Peer peer) {
        if (manager == null || channel == null) {
            start();
            callback.onError("Todavía no está el canal Miracast. Pulsa buscar y vuelve a intentar.");
            return;
        }
        if (connecting && target != null && peer != null && target.address != null
                && peer.address != null && target.address.equalsIgnoreCase(peer.address)) {
            Diag.log("Sigo esperando a " + peer.name + ". No reinicio la invitación.");
            callback.onStatus("Sigo esperando a " + peer.name + ". Acepta el aviso en la tele.");
            return;
        }
        target = peer;
        connecting = true;
        keepLinkUntil = 0;
        activeLocal = null;
        linkTries = 0;
        resolvingLink = false;
        Diag.log("Conecto " + peer.name + " " + peer.address + " " + peer.detail);
        callback.onStatus("Conectando por Miracast con " + peer.name + "…");
        boolean invited = peer.detail != null && (peer.detail.contains("invitado") || peer.detail.contains("conectado"));
        if (invited) {
            Diag.log("La tele ya está invitada. Espero el enlace sin cancelarlo.");
            readLink();
            return;
        }
        try {
            manager.cancelConnect(channel, new WifiP2pManager.ActionListener() {
                @Override public void onSuccess() { main.postDelayed(new Runnable() {
                    @Override public void run() { reallyConnect(peer); }
                }, 250); }
                @Override public void onFailure(int reason) { main.postDelayed(new Runnable() {
                    @Override public void run() { reallyConnect(peer); }
                }, 250); }
            });
        } catch (RuntimeException error) {
            reallyConnect(peer);
        }
    }

    private void reallyConnect(Peer peer) {
        if (!connecting || target != peer && target != null && peer != null && target.address != null
                && !target.address.equals(peer.address)) {
            return;
        }
        WifiP2pConfig config;
        try {
            config = configFor(peer);
        } catch (Exception error) {
            connecting = false;
            callback.onError("La dirección del televisor no es válida.");
            return;
        }
        try {
            manager.connect(channel, config, new WifiP2pManager.ActionListener() {
                @Override public void onSuccess() {
                    Diag.log("Petición enviada a " + peer.name);
                    callback.onStatus("Esperando a que " + peer.name + " acepte el enlace Miracast…");
                    main.postDelayed(new Runnable() {
                        @Override public void run() { readLink(); }
                    }, 800);
                }
                @Override public void onFailure(int reason) {
                    Diag.log("Conexión rechazada, motivo " + reason);
                    String alt = peer.address == null ? null : altMac.get(peer.address.toLowerCase(Locale.US));
                    if (alt != null && (retryFrom == null || !retryFrom.equalsIgnoreCase(peer.address))) {
                        retryFrom = peer.address;
                        callback.onStatus("Pruebo la otra dirección Miracast de " + peer.name + "…");
                        final Peer again = new Peer(peer.name, alt, peer.detail, true, peer.controlPort);
                        main.postDelayed(new Runnable() {
                            @Override public void run() { reallyConnect(again); }
                        }, 350);
                        return;
                    }
                    connecting = false;
                    dropGroupBeforeScan = true;
                    callback.onError("No se pudo iniciar Miracast: " + failText(reason)
                            + ". En la tele deja abierta la pantalla de Screen Mirroring.");
                }
            });
        } catch (SecurityException error) {
            connecting = false;
            callback.onError("Android denegó la conexión Wi-Fi Direct. Acepta dispositivos cercanos y ubicación.");
        }
    }

    private WifiP2pConfig configFor(Peer peer) {
        WifiP2pConfig config;
        if (Build.VERSION.SDK_INT >= 29) {
            int band = preferFive ? WifiP2pConfig.GROUP_OWNER_BAND_AUTO : WifiP2pConfig.GROUP_OWNER_BAND_2GHZ;
            try {
                config = new WifiP2pConfig.Builder()
                        .setDeviceAddress(MacAddress.fromString(peer.address))
                        .setGroupOperatingBand(band)
                        .setGroupClientIpProvisioningMode(WifiP2pConfig.GROUP_CLIENT_IP_PROVISIONING_MODE_IPV4_DHCP)
                        .build();
            } catch (RuntimeException error) {
                config = new WifiP2pConfig.Builder()
                        .setDeviceAddress(MacAddress.fromString(peer.address))
                        .setGroupOperatingBand(band)
                        .build();
            }
        } else {
            config = new WifiP2pConfig();
            config.deviceAddress = peer.address;
        }
        config.groupOwnerIntent = 15;
        if (config.wps == null) config.wps = new WpsInfo();
        config.wps.setup = WpsInfo.PBC;
        return config;
    }

    private void discover() {
        if (!scanning || connecting || manager == null || channel == null) return;
        if (System.currentTimeMillis() < keepLinkUntil && activeLocal != null) return;
        if (System.currentTimeMillis() - lastDiscoverMs < 1800) {
            main.postDelayed(discoverFallback, 1800);
            return;
        }
        if (discoveryOn && System.currentTimeMillis() - lastDiscoverMs < 20000) {
            requestPeers();
            return;
        }
        if (dropGroupBeforeScan) {
            dropGroupBeforeScan = false;
            try {
                manager.removeGroup(channel, new WifiP2pManager.ActionListener() {
                    @Override public void onSuccess() { main.postDelayed(discoverFallback, 350); }
                    @Override public void onFailure(int reason) { main.postDelayed(discoverFallback, 350); }
                });
                return;
            } catch (RuntimeException ignored) {
            }
        }
        lastDiscoverMs = System.currentTimeMillis();
        final int kind = scanKind;
        final int freq = SOCIAL_FREQS[freqIndex % SOCIAL_FREQS.length];
        final WifiP2pManager.ActionListener listener = new WifiP2pManager.ActionListener() {
            @Override public void onSuccess() {
                discoverFailures = 0;
                discoveryOn = true;
                Diag.log("Búsqueda Miracast activa, modo " + kind);
                callback.onStatus(kind == 0
                        ? "Buscando en los canales 1, 6 y 11. Deja la tele en Screen Mirroring."
                        : kind == 1
                        ? "Buscando Miracast en " + freq + " MHz. Deja la tele en Screen Mirroring."
                        : "Buscando en el canal de tu Wi-Fi. Si no sale, la tele suele estar en 2,4 GHz.");
                main.postDelayed(new Runnable() {
                    @Override public void run() { requestPeers(); }
                }, 1200);
            }
            @Override public void onFailure(int reason) {
                requestPeers();
                if (reason == WifiP2pManager.BUSY) {
                    discoveryOn = true;
                    return;
                }
                discoverFailures++;
                discoveryOn = false;
                Diag.log("Búsqueda Miracast falló, modo " + kind + ", motivo " + reason);
                advanceScan();
                if (discoverFailures >= 6) reopenChannel();
                else main.postDelayed(discoverFallback, 1000);
            }
        };
        try {
            boolean started = false;
            if (scanKind == 0) started = invokeSocial(listener);
            if (!started) manager.discoverPeers(channel, listener);
        } catch (SecurityException error) {
            callback.onError("Falta permiso de dispositivos cercanos para buscar Miracast.");
        } catch (RuntimeException error) {
            advanceScan();
            main.postDelayed(discoverFallback, 1000);
        }
    }

    private void advanceScan() {
        if (scanKind == 0) {
            scanKind = 1;
            freqIndex = 0;
        } else if (scanKind == 1) {
            freqIndex++;
            if (freqIndex % SOCIAL_FREQS.length == 0) scanKind = 2;
        } else {
            scanKind = 0;
            freqIndex = 0;
        }
    }

    private boolean invokeFreq(WifiP2pManager.ActionListener listener, int freq) {
        try {
            java.lang.reflect.Method method = manager.getClass().getMethod(
                    "discoverPeersOnSpecificFrequency",
                    WifiP2pManager.Channel.class,
                    int.class,
                    WifiP2pManager.ActionListener.class);
            method.invoke(manager, channel, Integer.valueOf(freq), listener);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private boolean invokeSocial(WifiP2pManager.ActionListener listener) {
        try {
            java.lang.reflect.Method method = manager.getClass().getMethod(
                    "discoverPeersOnSocialChannels",
                    WifiP2pManager.Channel.class,
                    WifiP2pManager.ActionListener.class);
            method.invoke(manager, channel, listener);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void reopenChannel() {
        if (!scanning || connecting) return;
        long now = System.currentTimeMillis();
        if (now - lastReopenMs < 15000) {
            callback.onStatus("La búsqueda estaba parada. La retomo en unos segundos.");
            main.postDelayed(discoverFallback, 4000);
            return;
        }
        lastReopenMs = now;
        discoverFailures = 0;
        callback.onStatus("Reiniciando la búsqueda Miracast…");
        unregister();
        channel = null;
        if (manager == null) return;
        channel = manager.initialize(context, Looper.getMainLooper(), new WifiP2pManager.ChannelListener() {
            @Override public void onChannelDisconnected() { channel = null; }
        });
        if (channel == null) {
            callback.onError("Android no reabrió el canal Wi-Fi Direct.");
            return;
        }
        register();
        announceAndDiscover();
    }

    private void requestPeers() {
        if (manager == null || channel == null) return;
        try {
            manager.requestPeers(channel, new WifiP2pManager.PeerListListener() {
                @Override public void onPeersAvailable(WifiP2pDeviceList list) {
                    publish(list);
                }
            });
        } catch (SecurityException error) {
            callback.onError("Falta permiso para leer los dispositivos Miracast.");
        }
    }

    private void publish(WifiP2pDeviceList list) {
        ArrayList<Peer> peers = new ArrayList<Peer>();
        Collection<WifiP2pDevice> devices = list == null ? null : list.getDeviceList();
        if (devices != null) {
            for (WifiP2pDevice device : devices) {
                Peer peer = toPeer(device);
                if (peer != null) peers.add(peer);
            }
        }
        if (peers.isEmpty()) {
            if (!lastPeers.isEmpty() && scanning && System.currentTimeMillis() - lastPeerSeenMs < 45000) {
                emit();
                return;
            }
            lastPeers.clear();
        } else {
            emptyStreak = 0;
            lastPeerSeenMs = System.currentTimeMillis();
            lastPeers.clear();
            lastPeers.addAll(peers);
        }
        emit();
    }

    private void emit() {
        ArrayList<Peer> all = new ArrayList<Peer>(lastPeers);
        for (int i = 0; i < extras.size(); i++) {
            Peer extra = extras.get(i);
            if (!containsAddress(all, extra.address)) all.add(extra);
        }
        callback.onPeers(all);
        if (scanning && !connecting) {
            if (all.isEmpty()) {
                callback.onStatus(locationOn()
                        ? "Buscando Miracast… En la tele abre Screen Mirroring y quédate ahí."
                        : "Activa la ubicación del móvil. Sin eso Android deja la lista Miracast vacía.");
            } else {
                callback.onStatus("Encontrados " + all.size() + ". Toca Conectar en el televisor.");
            }
        }
    }

    public void offerLan(final String name, final String ip, final boolean connect) {
        if (ip == null || ip.length() == 0) return;
        new Thread(new Runnable() {
            @Override public void run() {
                boolean rtsp = portOpen(ip, 7236);
                String mac = readArp(ip);
                if (mac == null) {
                    poke(ip);
                    mac = readArp(ip);
                }
                final String found = mac;
                final boolean open = rtsp;
                main.post(new Runnable() {
                    @Override public void run() {
                        if (open) {
                            Diag.log(name + " " + ip + " acepta RTSP 7236");
                            String local = LanFinder.lanIpv4();
                            callback.onStatus(name + " acepta Miracast en la Wi-Fi.");
                            callback.onLinked(ip, 7236, local);
                            return;
                        }
                        if (found == null) {
                            Diag.log(name + " " + ip + " sin MAC en ARP y sin puerto 7236");
                            callback.onStatus(name + " está en la Wi-Fi (" + ip + "), pero Android aún no da su dirección Miracast. Abre Screen Mirroring en la tele.");
                            return;
                        }
                        String flipped = flipMac(found);
                        Diag.log(name + " " + ip + " MAC " + found + " / " + flipped);
                        altMac.put(found.toLowerCase(Locale.US), flipped);
                        altMac.put(flipped.toLowerCase(Locale.US), found);
                        ArrayList<Peer> add = new ArrayList<Peer>();
                        add.add(new Peer(name, found, "Misma Wi-Fi · " + ip, true, 7236));
                        rememberExtras(add);
                        if (connect) {
                            retryFrom = null;
                            callback.onStatus("Conecto por Miracast con " + name + "…");
                            connect(new Peer(name, found, "Misma Wi-Fi · " + ip, true, 7236));
                        }
                    }
                });
            }
        }, "espejo-arp").start();
    }

    private void rememberExtras(ArrayList<Peer> add) {
        boolean changed = false;
        for (int i = 0; i < add.size(); i++) {
            Peer peer = add.get(i);
            if (peer.address == null) continue;
            if (containsAddress(extras, peer.address) || containsAddress(lastPeers, peer.address)) continue;
            extras.add(peer);
            changed = true;
        }
        if (changed) emit();
    }

    private static boolean containsAddress(ArrayList<Peer> list, String address) {
        if (address == null) return false;
        for (int i = 0; i < list.size(); i++) {
            if (address.equalsIgnoreCase(list.get(i).address)) return true;
        }
        return false;
    }

    private void maybeSwitchScan() {
        if (!scanning || connecting || manager == null || channel == null) return;
        if (!lastPeers.isEmpty()) return;
        long now = System.currentTimeMillis();
        if (now - lastSwitchMs < 12000) return;
        lastSwitchMs = now;
        scanKind = scanKind == 2 ? 0 : 2;
        discoveryOn = false;
        lastDiscoverMs = 0;
        Diag.log("Cambio búsqueda a modo " + scanKind);
        discover();
    }

    private void harvestDirect() {
        long now = System.currentTimeMillis();
        if (now - lastWifiScanMs < 12000) return;
        lastWifiScanMs = now;
        try {
            WifiManager wifi = (WifiManager) context.getSystemService(Context.WIFI_SERVICE);
            if (wifi == null) return;
            try {
                wifi.startScan();
            } catch (RuntimeException ignored) {
            }
            List<ScanResult> results = wifi.getScanResults();
            if (results == null) return;
            ArrayList<Peer> add = new ArrayList<Peer>();
            for (int i = 0; i < results.size(); i++) {
                ScanResult result = results.get(i);
                String ssid = result.SSID == null ? "" : result.SSID;
                if (ssid.startsWith("\"")) ssid = ssid.replace("\"", "");
                if (!ssid.startsWith("DIRECT-") && !ssid.startsWith("DIRECT_")) continue;
                if (result.BSSID == null) continue;
                String name = ssid;
                int dash = ssid.indexOf('-', 7);
                if (dash > 0 && dash + 1 < ssid.length()) name = ssid.substring(dash + 1);
                if (name.length() == 0) name = ssid;
                add.add(new Peer(name, result.BSSID, "Miracast · " + ssid, true, 7236));
            }
            if (!add.isEmpty()) rememberExtras(add);
        } catch (SecurityException error) {
            callback.onStatus("Android bloqueó la lista de redes. Acepta ubicación y dispositivos cercanos.");
        }
    }

    private boolean locationOn() {
        try {
            LocationManager locations = (LocationManager) context.getSystemService(Context.LOCATION_SERVICE);
            if (locations == null) return true;
            if (Build.VERSION.SDK_INT >= 28) return locations.isLocationEnabled();
            return true;
        } catch (RuntimeException error) {
            return true;
        }
    }

    private static boolean portOpen(String ip, int port) {
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(ip, port), 500);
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

    private static void poke(String ip) {
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(ip, 7), 300);
        } catch (Exception ignored) {
        } finally {
            try {
                socket.close();
            } catch (Exception ignored) {
            }
        }
    }

    private static String readArp(String ip) {
        BufferedReader reader = null;
        try {
            reader = new BufferedReader(new InputStreamReader(new FileInputStream("/proc/net/arp")));
            String line = reader.readLine();
            while ((line = reader.readLine()) != null) {
                String[] parts = line.trim().split("\\s+");
                if (parts.length < 4 || !ip.equals(parts[0])) continue;
                String mac = parts[3];
                if (mac != null && mac.indexOf(':') > 0 && !"00:00:00:00:00:00".equals(mac)) return mac;
            }
        } catch (Exception ignored) {
        } finally {
            if (reader != null) {
                try {
                    reader.close();
                } catch (Exception ignored) {
                }
            }
        }
        return null;
    }

    private static String flipMac(String mac) {
        String[] parts = mac.split(":");
        if (parts.length != 6) return mac;
        try {
            int first = Integer.parseInt(parts[0], 16) ^ 0x02;
            parts[0] = String.format(Locale.US, "%02x", first & 0xff);
        } catch (NumberFormatException error) {
            return mac;
        }
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) out.append(':');
            out.append(parts[i]);
        }
        return out.toString();
    }

    private Peer toPeer(WifiP2pDevice device) {
        if (device == null || device.deviceAddress == null) return null;
        WifiP2pWfdInfo wfd = device.getWfdInfo();
        boolean display = device.primaryDeviceType != null
                && (device.primaryDeviceType.startsWith("7-") || device.primaryDeviceType.contains("0050F204"));
        boolean miracast = false;
        int port = 7236;
        String kind = "Wi-Fi Direct";
        if (wfd != null && wfd.isEnabled()) {
            int type = wfd.getDeviceType();
            port = wfd.getControlPort() > 0 ? wfd.getControlPort() : 7236;
            if (type == WifiP2pWfdInfo.DEVICE_TYPE_PRIMARY_SINK
                    || type == WifiP2pWfdInfo.DEVICE_TYPE_SECONDARY_SINK
                    || type == WifiP2pWfdInfo.DEVICE_TYPE_SOURCE_OR_PRIMARY_SINK) {
                miracast = true;
                kind = "Miracast";
            } else if (type == WifiP2pWfdInfo.DEVICE_TYPE_WFD_SOURCE) {
                kind = "Miracast (otro móvil)";
            }
        }
        String dump = device.toString();
        if (!miracast && dump != null && (dump.contains("WFD") || dump.contains("wfd") || dump.contains("Miracast"))) {
            if (dump.contains("SOURCE") && !dump.contains("SINK") && !dump.contains("Sink")) {
                kind = "Miracast (otro móvil)";
            } else {
                miracast = true;
                kind = "Miracast";
            }
        } else if (!miracast && display) {
            kind = "Pantalla Wi-Fi Direct";
            miracast = true;
        }
        if (!miracast && !showPlain) return null;
        String name = device.deviceName == null || device.deviceName.length() == 0
                ? device.deviceAddress : device.deviceName;
        String detail = kind + " · " + statusText(device.status);
        return new Peer(name, device.deviceAddress, detail, miracast, port);
    }

    private void register() {
        if (registered) return;
        receiver = new BroadcastReceiver() {
            @Override public void onReceive(Context ctx, Intent intent) {
                String action = intent.getAction();
                if (WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION.equals(action)) {
                    requestPeers();
                } else if (WifiP2pManager.WIFI_P2P_DISCOVERY_CHANGED_ACTION.equals(action)) {
                    int state = intent.getIntExtra(WifiP2pManager.EXTRA_DISCOVERY_STATE, -1);
                    requestPeers();
                    if (state == WifiP2pManager.WIFI_P2P_DISCOVERY_STARTED) discoveryOn = true;
                    if (state == WifiP2pManager.WIFI_P2P_DISCOVERY_STOPPED) {
                        discoveryOn = false;
                        if (scanning && !connecting && System.currentTimeMillis() >= keepLinkUntil) {
                            main.removeCallbacks(discoverFallback);
                            main.postDelayed(discoverFallback, 500);
                        }
                    }
                } else if (WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION.equals(action)) {
                    NetworkInfo info = readNetwork(intent);
                    Diag.log("Estado del enlace: " + (info == null ? "sin dato" : String.valueOf(info.getState())));
                    if (info != null && info.isConnected() && connecting) {
                        readLink();
                    }
                } else if (WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION.equals(action)) {
                    int state = intent.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1);
                    if (state == WifiP2pManager.WIFI_P2P_STATE_DISABLED) {
                        callback.onError("Wi-Fi Direct está apagado. Activa el Wi-Fi.");
                    }
                }
            }
        };
        IntentFilter filter = new IntentFilter();
        filter.addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION);
        filter.addAction(WifiP2pManager.WIFI_P2P_DISCOVERY_CHANGED_ACTION);
        filter.addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION);
        filter.addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION);
        if (Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED);
        } else {
            context.registerReceiver(receiver, filter);
        }
        registered = true;
    }

    private void unregister() {
        if (!registered || receiver == null) return;
        try {
            context.unregisterReceiver(receiver);
        } catch (Exception ignored) {
        }
        registered = false;
        receiver = null;
    }

    private NetworkInfo readNetwork(Intent intent) {
        if (Build.VERSION.SDK_INT >= 33) {
            return intent.getParcelableExtra(WifiP2pManager.EXTRA_NETWORK_INFO, NetworkInfo.class);
        }
        return intent.getParcelableExtra(WifiP2pManager.EXTRA_NETWORK_INFO);
    }

    private void readLink() {
        if (manager == null || channel == null || !connecting) return;
        try {
            manager.requestConnectionInfo(channel, new WifiP2pManager.ConnectionInfoListener() {
                @Override public void onConnectionInfoAvailable(final WifiP2pInfo info) {
                    if (!connecting) return;
                    if (info == null || !info.groupFormed) {
                        if (linkTries < 40) {
                            linkTries++;
                            callback.onStatus("Enlace iniciado. Esperando la IP (" + linkTries + "/12)…");
                            main.postDelayed(new Runnable() {
                                @Override public void run() { readLink(); }
                            }, 700);
                        } else {
                            connecting = false;
                            dropGroupBeforeScan = true;
                            callback.onError("El televisor no completó el enlace Wi-Fi Direct. Acepta el aviso en la tele y pulsa conectar otra vez.");
                        }
                        return;
                    }
                    try {
                        manager.requestGroupInfo(channel, new WifiP2pManager.GroupInfoListener() {
                            @Override public void onGroupInfoAvailable(WifiP2pGroup group) {
                                finishLink(info, group);
                            }
                        });
                    } catch (SecurityException error) {
                        finishLink(info, null);
                    }
                }
            });
        } catch (SecurityException error) {
            callback.onError("Falta permiso para leer la IP del enlace Miracast.");
        }
    }

    private void finishLink(final WifiP2pInfo info, final WifiP2pGroup group) {
        if (!connecting || target == null || resolvingLink) return;
        resolvingLink = true;
        final Peer peer = target;
        final int port = peer.controlPort > 0 ? peer.controlPort : 7236;
        final boolean owner = info != null && info.isGroupOwner;
        final String go = info != null && info.groupOwnerAddress != null
                ? info.groupOwnerAddress.getHostAddress() : null;
        new Thread(new Runnable() {
            @Override public void run() {
                if (owner) {
                    try {
                        Thread.sleep(500);
                    } catch (InterruptedException ignored) {
                    }
                }
                Iface iface = p2pIface != null ? p2pIface : findIface(owner && isIpv4(go) ? go : null);
                String local = null;
                String sink = null;
                if (owner && isIpv4(go)) local = go;
                if (!owner && isIpv4(go) && (local == null || !go.equals(local))) sink = go;
                if (sink == null && !owner && isIpv6(go)) sink = go;
                if (local == null && iface != null) local = iface.ip;
                if (local == null) local = p2pAddressOnly();
                if (iface == null && local != null) iface = findIface(local);
                if (iface == null && p2pIface != null) iface = p2pIface;
                int clients = 0;
                if (group != null && group.getClientList() != null) {
                    clients = group.getClientList().size();
                    for (WifiP2pDevice client : group.getClientList()) {
                        Diag.log("Cliente " + client.deviceName + " " + client.deviceAddress + " estado " + client.status);
                    }
                }
                pingSweep(local);
                StringBuilder neigh = new StringBuilder();
                ArrayList<String> ips = neighbors(local, neigh);
                Diag.log("Grupo owner=" + owner + " local=" + local + " clientes=" + clients + " vecinos=" + neigh);
                if (sink != null && reach(iface, local, sink, port) < 2 && reach(iface, local, sink, 7250) < 2) {
                    Diag.log(sink + " todavía no acepta Miracast");
                    sink = null;
                }
                if (sink == null) {
                    for (int i = 0; i < ips.size(); i++) {
                        String ip = ips.get(i);
                        int hit = reach(iface, local, ip, port);
                        if (hit < 2) hit = Math.max(hit, reach(iface, local, ip, 7250));
                        Diag.log("Prueba " + ip + " resultado " + hit);
                        if (hit >= 2) {
                            sink = ip;
                            break;
                        }
                    }
                }
                if (sink == null && ips.isEmpty() && isIpv4(local)) {
                    String swept = sweep(iface, local, port);
                    if (swept != null) sink = swept;
                }
                final String foundSink = sink;
                final String foundLocal = local == null ? p2pAddressOnly() : local;
                final Iface foundIface = iface != null ? iface : p2pIface;
                final String reason = explain(owner, go, foundLocal, group);
                final int clientCount = clients;
                main.post(new Runnable() {
                    @Override public void run() {
                        resolvingLink = false;
                        if (!connecting || target == null) return;
                        if (foundSink == null || foundLocal == null) {
                            int limit = clientCount > 0 ? 4 : 12;
                            if (linkTries < limit) {
                                linkTries++;
                                callback.onStatus("Enlace hecho. Buscando la IP del televisor (" + linkTries + "/12)…");
                                main.postDelayed(new Runnable() {
                                    @Override public void run() { readLink(); }
                                }, 900);
                                return;
                            }
                            connecting = false;
                            dropGroupBeforeScan = true;
                            try {
                                if (manager != null && channel != null) manager.removeGroup(channel, null);
                            } catch (Exception ignored) {
                            }
                            callback.onError(reason);
                            return;
                        }
                        activeNetwork = foundIface == null ? null : foundIface.network;
                        activeLocal = foundLocal;
                        keepLinkUntil = System.currentTimeMillis() + 2L * 60L * 60L * 1000L;
                        connecting = false;
                        callback.onLinked(foundSink, port, foundLocal);
                    }
                });
            }
        }, "espejo-ip").start();
    }

    private static String explain(boolean owner, String go, String local, WifiP2pGroup group) {
        int clients = 0;
        if (group != null && group.getClientList() != null) clients = group.getClientList().size();
        if (owner && clients == 0) {
            return "El móvil creó el grupo Wi-Fi Direct, pero el televisor no entró (no tiene IP). Acepta el aviso en la tele y pulsa conectar otra vez.";
        }
        if (local == null) {
            return "El enlace Miracast no tiene IP todavía. Deja la tele en Screen Mirroring y pulsa conectar otra vez.";
        }
        String role = owner ? "este móvil es el grupo " + local : "la tele debería ser el grupo"
                + (isIpv4(go) ? " " + go : "");
        return "No encuentro la IP del televisor. " + role
                + (clients > 0 ? ". Hay " + clients + " equipos en el grupo, pero no responden en el puerto Miracast." : ".")
                + " Acepta la invitación en la tele y reintenta.";
    }

    private Iface findIface(String prefer) {
        ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) return null;
        Network[] networks = cm.getAllNetworks();
        Iface fallback = null;
        for (int i = 0; i < networks.length; i++) {
            LinkProperties links = cm.getLinkProperties(networks[i]);
            if (links == null) continue;
            String name = links.getInterfaceName() == null ? "" : links.getInterfaceName();
            List<LinkAddress> addresses = links.getLinkAddresses();
            for (int j = 0; j < addresses.size(); j++) {
                if (!(addresses.get(j).getAddress() instanceof Inet4Address)) continue;
                String ip = addresses.get(j).getAddress().getHostAddress();
                if (!isIpv4(ip)) continue;
                boolean p2p = name.contains("p2p") || isP2pSubnet(ip);
                if (prefer != null && prefer.equals(ip)) {
                    Iface hit = new Iface();
                    hit.network = networks[i];
                    hit.ip = ip;
                    return hit;
                }
                if (p2p && fallback == null) {
                    fallback = new Iface();
                    fallback.network = networks[i];
                    fallback.ip = ip;
                }
            }
        }
        return fallback;
    }

    private static String p2pAddressOnly() {
        try {
            ArrayList<NetworkInterface> faces = Collections.list(NetworkInterface.getNetworkInterfaces());
            for (int i = 0; i < faces.size(); i++) {
                NetworkInterface nif = faces.get(i);
                if (!nif.isUp() || nif.isLoopback()) continue;
                String name = nif.getName() == null ? "" : nif.getName();
                ArrayList<InetAddress> addrs = Collections.list(nif.getInetAddresses());
                for (int j = 0; j < addrs.size(); j++) {
                    InetAddress addr = addrs.get(j);
                    if (!(addr instanceof Inet4Address) || addr.isLoopbackAddress()) continue;
                    String host = addr.getHostAddress();
                    if (name.contains("p2p") || isP2pSubnet(host)) return host;
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static boolean isP2pSubnet(String ip) {
        return ip != null && (ip.startsWith("192.168.49.") || ip.startsWith("192.168.179.") || ip.startsWith("192.168.137."));
    }

    private void watchP2p() {
        if (p2pCallback != null) return;
        final ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) return;
        p2pCallback = new ConnectivityManager.NetworkCallback() {
            @Override public void onAvailable(Network network) {
                noteP2p(cm, network);
            }
            @Override public void onLinkPropertiesChanged(Network network, LinkProperties links) {
                noteLink(network, links);
            }
        };
        try {
            NetworkRequest request = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .build();
            cm.registerNetworkCallback(request, p2pCallback);
        } catch (RuntimeException ignored) {
            p2pCallback = null;
        }
    }

    private void noteP2p(ConnectivityManager cm, Network network) {
        try {
            noteLink(network, cm.getLinkProperties(network));
        } catch (RuntimeException ignored) {
        }
    }

    private void noteLink(Network network, LinkProperties links) {
        if (links == null) return;
        String name = links.getInterfaceName() == null ? "" : links.getInterfaceName();
        List<LinkAddress> addresses = links.getLinkAddresses();
        for (int i = 0; i < addresses.size(); i++) {
            if (!(addresses.get(i).getAddress() instanceof Inet4Address)) continue;
            String ip = addresses.get(i).getAddress().getHostAddress();
            if (!isIpv4(ip)) continue;
            if (!name.contains("p2p") && !isP2pSubnet(ip)) continue;
            Iface hit = new Iface();
            hit.network = network;
            hit.ip = ip;
            p2pIface = hit;
        }
    }

    private static String sweep(Iface iface, String local, int port) {
        int dot = local.lastIndexOf('.');
        if (dot < 0) return null;
        String prefix = local.substring(0, dot + 1);
        int self;
        try {
            self = Integer.parseInt(local.substring(dot + 1));
        } catch (Exception error) {
            return null;
        }
        StringBuilder line = new StringBuilder("barrido");
        String open = null;
        String alive = null;
        for (int host = 2; host <= 6; host++) {
            if (host == self) continue;
            String ip = prefix + host;
            int hit = reach(iface, local, ip, port);
            line.append(' ').append(host).append('=').append(hit);
            if (hit >= 2 && open == null) open = ip;
            else if (hit == 1 && alive == null) alive = ip;
        }
        Diag.log(line.toString());
        if (alive != null && open == null) Diag.log("Hay un equipo en " + alive + " pero no tiene el puerto Miracast abierto");
        return open;
    }

    private static ArrayList<String> neighbors(String local, StringBuilder log) {
        ArrayList<String> ips = new ArrayList<String>();
        Process process = null;
        try {
            process = Runtime.getRuntime().exec(new String[] {"/system/bin/ip", "neigh", "show"});
            BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()));
            String line;
            while ((line = reader.readLine()) != null) {
                String ip = firstIpv4(line);
                if (!isIpv4(ip) || ip.equals(local)) continue;
                if (local != null && !same24(local, ip) && !isP2pSubnet(ip)) continue;
                String lower = line.toLowerCase(Locale.US);
                if (lower.contains("failed") || lower.contains("incomplete")) {
                    if (log.length() < 180) log.append(ip).append(" caido ");
                    continue;
                }
                if (!ips.contains(ip)) ips.add(ip);
                if (log.length() < 180) log.append(ip).append(' ');
            }
            reader.close();
            process.waitFor();
        } catch (Exception error) {
            log.append("ip-neigh-error ").append(error.getClass().getSimpleName()).append(' ');
        } finally {
            if (process != null) process.destroy();
        }
        readArpTable(local, ips, log);
        if (ips.isEmpty() && log.length() == 0) log.append("ninguno");
        return ips;
    }

    private static void readArpTable(String local, ArrayList<String> ips, StringBuilder log) {
        BufferedReader reader = null;
        try {
            reader = new BufferedReader(new java.io.FileReader("/proc/net/arp"));
            String line;
            boolean any = false;
            while ((line = reader.readLine()) != null) {
                String[] parts = line.trim().split("\\s+");
                if (parts.length < 4 || !isIpv4(parts[0])) continue;
                if (local != null && parts[0].equals(local)) continue;
                if (local != null && !same24(local, parts[0]) && !isP2pSubnet(parts[0])) continue;
                String mac = normalizeMac(parts[3]);
                if ("000000000000".equals(mac)) {
                    log.append(parts[0]).append(" sin-mac ");
                    continue;
                }
                any = true;
                if (!ips.contains(parts[0])) ips.add(parts[0]);
                log.append("arp ").append(parts[0]).append(' ').append(parts[3]).append(' ');
            }
            if (!any) log.append("arp vacio ");
        } catch (Exception error) {
            log.append("arp-error ").append(error.getMessage()).append(' ');
        } finally {
            if (reader != null) {
                try {
                    reader.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private static void pingSweep(String local) {
        if (!isIpv4(local)) return;
        int dot = local.lastIndexOf('.');
        final String prefix = local.substring(0, dot + 1);
        int self;
        try {
            self = Integer.parseInt(local.substring(dot + 1));
        } catch (Exception error) {
            return;
        }
        ArrayList<Thread> threads = new ArrayList<Thread>();
        for (int host = 1; host <= 16; host++) {
            if (host == self) continue;
            final String ip = prefix + host;
            Thread thread = new Thread(new Runnable() {
                @Override public void run() {
                    Process process = null;
                    try {
                        process = Runtime.getRuntime().exec(new String[] {"/system/bin/ping", "-c", "1", "-W", "1", ip});
                        process.waitFor();
                    } catch (Exception ignored) {
                    } finally {
                        if (process != null) process.destroy();
                    }
                }
            });
            threads.add(thread);
            thread.start();
        }
        for (int i = 0; i < threads.size(); i++) {
            try {
                threads.get(i).join(1200);
            } catch (InterruptedException ignored) {
            }
        }
    }

    private static String leaseIp(String local) {
        String[] paths = new String[] {
                "/data/misc/dhcp/dnsmasq.leases",
                "/data/misc/dhcp/dnsmasq.p2p.leases",
                "/data/vendor/wifi/dhcp/dnsmasq.leases"
        };
        for (int i = 0; i < paths.length; i++) {
            String ip = leaseFile(paths[i], local);
            if (ip != null) return ip;
        }
        return null;
    }

    private static String leaseFile(String path, String local) {
        BufferedReader reader = null;
        try {
            reader = new BufferedReader(new java.io.FileReader(path));
            String line;
            while ((line = reader.readLine()) != null) {
                String[] parts = line.trim().split("\\s+");
                for (int i = 0; i < parts.length; i++) {
                    if (!isIpv4(parts[i]) || parts[i].equals(local)) continue;
                    if (local == null || same24(local, parts[i]) || isP2pSubnet(parts[i])) return parts[i];
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (reader != null) {
                try {
                    reader.close();
                } catch (Exception ignored) {
                }
            }
        }
        return null;
    }

    private static ArrayList<String> macs(WifiP2pGroup group, String peerMac) {
        ArrayList<String> list = new ArrayList<String>();
        if (peerMac != null) list.add(normalizeMac(peerMac));
        if (group != null) {
            if (group.getOwner() != null && group.getOwner().deviceAddress != null) {
                list.add(normalizeMac(group.getOwner().deviceAddress));
            }
            Collection<WifiP2pDevice> clients = group.getClientList();
            if (clients != null) {
                for (WifiP2pDevice client : clients) {
                    if (client.deviceAddress != null) list.add(normalizeMac(client.deviceAddress));
                }
            }
        }
        return list;
    }

    private static String neighborIp(String local, ArrayList<String> macs) {
        String fromNeigh = readNeigh(local, macs);
        if (fromNeigh != null) return fromNeigh;
        return readArp(local, macs);
    }

    private static String readNeigh(String local, ArrayList<String> macs) {
        Process process = null;
        try {
            process = Runtime.getRuntime().exec(new String[] {"/system/bin/ip", "neigh", "show"});
            BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()));
            String line;
            String fallback = null;
            while ((line = reader.readLine()) != null) {
                String ip = firstIpv4(line);
                if (!isIpv4(ip) || ip.equals(local)) continue;
                if (local != null && !same24(local, ip) && !isP2pSubnet(ip)) continue;
                String mac = macIn(line);
                if (mac != null && macs.contains(mac)) {
                    reader.close();
                    return ip;
                }
                if (fallback == null && (isP2pSubnet(ip) || (local != null && same24(local, ip)))) fallback = ip;
            }
            reader.close();
            process.waitFor();
            return fallback;
        } catch (Exception error) {
            return null;
        } finally {
            if (process != null) process.destroy();
        }
    }

    private static String readArp(String local, ArrayList<String> macs) {
        try {
            BufferedReader reader = new BufferedReader(new java.io.FileReader("/proc/net/arp"));
            String line;
            String fallback = null;
            while ((line = reader.readLine()) != null) {
                String[] parts = line.trim().split("\\s+");
                if (parts.length < 4 || !isIpv4(parts[0]) || parts[0].equals(local)) continue;
                String mac = normalizeMac(parts[3]);
                if ("000000000000".equals(mac)) continue;
                if (macs.contains(mac)) {
                    reader.close();
                    return parts[0];
                }
                if (fallback == null && (isP2pSubnet(parts[0]) || (local != null && same24(local, parts[0])))) {
                    fallback = parts[0];
                }
            }
            reader.close();
            return fallback;
        } catch (Exception error) {
            return null;
        }
    }

    private static String probe(final Iface iface, final String local, final int port) {
        final String prefix = local.substring(0, local.lastIndexOf('.') + 1);
        int self;
        try {
            self = Integer.parseInt(local.substring(prefix.length()));
        } catch (Exception error) {
            return null;
        }
        final String[] open = new String[1];
        final String[] alive = new String[1];
        ArrayList<Thread> batch = new ArrayList<Thread>();
        for (int host = 1; host <= 20; host++) {
            if (host == self) continue;
            final String ip = prefix + host;
            Thread thread = new Thread(new Runnable() {
                @Override public void run() {
                    if (open[0] != null) return;
                    int alt = port == 7236 ? 7250 : 7236;
                    int hit = reach(iface, local, ip, port);
                    if (hit < 2) hit = Math.max(hit, reach(iface, local, ip, alt));
                    if (hit >= 2) {
                        synchronized (open) {
                            if (open[0] == null) open[0] = ip;
                        }
                    } else if (hit == 1 && alive[0] == null) {
                        synchronized (alive) {
                            if (alive[0] == null) alive[0] = ip;
                        }
                    }
                }
            });
            batch.add(thread);
            thread.start();
            if (batch.size() == 10) {
                joinAll(batch);
                batch.clear();
                if (open[0] != null) return open[0];
            }
        }
        joinAll(batch);
        return open[0] != null ? open[0] : alive[0];
    }

    private static void joinAll(ArrayList<Thread> threads) {
        for (int i = 0; i < threads.size(); i++) {
            try {
                threads.get(i).join(450);
            } catch (InterruptedException ignored) {
            }
        }
    }

    /** 2 = puerto abierto, 1 = el equipo existe (conexión rechazada), 0 = nada. */
    private static int reach(Iface iface, String local, String host, int port) {
        Socket socket = null;
        try {
            socket = new Socket();
            bindOut(socket, iface, local);
            socket.connect(new InetSocketAddress(literal(host), port), 250);
            return 2;
        } catch (ConnectException refused) {
            return 1;
        } catch (Exception error) {
            String message = error.getMessage() == null ? "" : error.getMessage().toLowerCase(Locale.US);
            if (message.contains("refused")) return 1;
            return 0;
        } finally {
            if (socket != null) {
                try {
                    socket.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private static void bindOut(Socket socket, Iface iface, String local) {
        if (iface != null && iface.network != null) {
            try {
                iface.network.bindSocket(socket);
                return;
            } catch (Exception ignored) {
            }
        }
        String source = iface != null && iface.ip != null ? iface.ip : local;
        if (!isIpv4(source)) return;
        try {
            socket.bind(new InetSocketAddress(literal(source), 0));
        } catch (Exception ignored) {
        }
    }

    private static InetAddress literal(String host) throws Exception {
        String[] parts = host.split("\\.");
        byte[] raw = new byte[] {
                (byte) Integer.parseInt(parts[0]),
                (byte) Integer.parseInt(parts[1]),
                (byte) Integer.parseInt(parts[2]),
                (byte) Integer.parseInt(parts[3])
        };
        return InetAddress.getByAddress(raw);
    }

    private static boolean isIpv6(String host) {
        return host != null && host.indexOf(':') >= 0 && host.indexOf('.') < 0;
    }

    private static boolean same24(String a, String b) {
        int aDot = a.lastIndexOf('.');
        int bDot = b.lastIndexOf('.');
        if (aDot < 0 || bDot < 0) return false;
        return a.substring(0, aDot).equals(b.substring(0, bDot));
    }

    private static String firstIpv4(String line) {
        String[] parts = line.trim().split("\\s+");
        if (parts.length == 0 || !isIpv4(parts[0])) return null;
        return parts[0];
    }

    private static String macIn(String line) {
        String[] parts = line.toLowerCase(Locale.US).split("\\s+");
        for (int i = 0; i < parts.length; i++) {
            String mac = normalizeMac(parts[i]);
            if (mac.length() == 12 && !"000000000000".equals(mac) && mac.matches("[0-9a-f]{12}")) return mac;
        }
        return null;
    }

    private static String normalizeMac(String mac) {
        if (mac == null) return "";
        return mac.toLowerCase(Locale.US).replace("-", "").replace(":", "");
    }

    private static boolean isIpv4(String host) {
        if (host == null || host.indexOf(':') >= 0 || host.indexOf('.') < 0) return false;
        return !host.startsWith("0.") && !"0.0.0.0".equals(host);
    }

    private static String statusText(int status) {
        if (status == WifiP2pDevice.CONNECTED) return "conectado";
        if (status == WifiP2pDevice.INVITED) return "invitado";
        if (status == WifiP2pDevice.FAILED) return "falló";
        if (status == WifiP2pDevice.UNAVAILABLE) return "no disponible";
        return "disponible";
    }

    private static String failText(int reason) {
        if (reason == WifiP2pManager.P2P_UNSUPPORTED) return "el chip no admite Wi-Fi Direct";
        if (reason == WifiP2pManager.BUSY) return "el Wi-Fi está ocupado, reintenta";
        if (reason == WifiP2pManager.ERROR) return "error del sistema";
        return "código " + reason;
    }
}
