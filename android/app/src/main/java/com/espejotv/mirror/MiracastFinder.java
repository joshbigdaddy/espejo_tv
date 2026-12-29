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
import android.net.NetworkInfo;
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
import java.io.InputStreamReader;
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
    private long lastDiscoverMs;
    private long lastReopenMs;
    private long keepLinkUntil;
    private final ArrayList<Peer> lastPeers = new ArrayList<Peer>();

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
                if (System.currentTimeMillis() - lastDiscoverMs > 12000) restartScan();
            }
            main.postDelayed(this, 2500);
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
        if (!scanning || connecting || System.currentTimeMillis() < keepLinkUntil) return;
        requestPeers();
        if (System.currentTimeMillis() - lastDiscoverMs > 10000) restartScan();
    }

    public void rescan() {
        if (scanning) restartScan();
    }

    public void restartScan() {
        if (connecting || System.currentTimeMillis() < keepLinkUntil) return;
        scanning = true;
        if (manager == null || channel == null) {
            scanning = false;
            start();
            return;
        }
        if (!registered) register();
        final int token = ++scanToken;
        main.removeCallbacks(discoverFallback);
        main.postDelayed(discoverFallback, 1800);
        try {
            manager.stopPeerDiscovery(channel, new WifiP2pManager.ActionListener() {
                @Override public void onSuccess() { armDiscover(token); }
                @Override public void onFailure(int reason) { armDiscover(token); }
            });
        } catch (RuntimeException error) {
            discover();
        }
    }

    private void armDiscover(final int token) {
        main.removeCallbacks(discoverFallback);
        main.postDelayed(new Runnable() {
            @Override public void run() {
                if (token == scanToken && scanning && !connecting) discover();
            }
        }, 900);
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
        callback.onStatus("Anunciando este móvil como fuente Miracast…");
        WifiP2pWfdInfo wfd = new WifiP2pWfdInfo();
        wfd.setEnabled(true);
        wfd.setDeviceType(WifiP2pWfdInfo.DEVICE_TYPE_WFD_SOURCE);
        wfd.setSessionAvailable(true);
        wfd.setControlPort(7236);
        wfd.setMaxThroughput(50);
        try {
            manager.setWfdInfo(channel, wfd, new WifiP2pManager.ActionListener() {
                @Override public void onSuccess() { discover(); }
                @Override public void onFailure(int reason) {
                    callback.onStatus(failText(reason) + " Sigo buscando pantallas que ya anuncian Miracast.");
                    discover();
                }
            });
        } catch (SecurityException error) {
            callback.onStatus("Android bloqueó el anuncio Miracast. Busco igual por Wi-Fi Direct.");
            discover();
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

    public void connect(final Peer peer) {
        if (manager == null || channel == null) {
            start();
            callback.onError("Todavía no está el canal Miracast. Pulsa buscar y vuelve a intentar.");
            return;
        }
        target = peer;
        connecting = true;
        keepLinkUntil = 0;
        linkTries = 0;
        resolvingLink = false;
        callback.onStatus("Conectando por Miracast con " + peer.name + "…");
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
                    callback.onStatus("Esperando a que " + peer.name + " acepte el enlace Miracast…");
                }
                @Override public void onFailure(int reason) {
                    connecting = false;
                    callback.onError("No se pudo iniciar Miracast: " + failText(reason));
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
            config = new WifiP2pConfig.Builder()
                    .setDeviceAddress(MacAddress.fromString(peer.address))
                    .setGroupOperatingBand(band)
                    .build();
        } else {
            config = new WifiP2pConfig();
            config.deviceAddress = peer.address;
        }
        config.groupOwnerIntent = 0;
        if (config.wps == null) config.wps = new WpsInfo();
        config.wps.setup = WpsInfo.PBC;
        return config;
    }

    private void discover() {
        if (!scanning || connecting || manager == null || channel == null) return;
        if (System.currentTimeMillis() < keepLinkUntil) return;
        lastDiscoverMs = System.currentTimeMillis();
        final WifiP2pManager.ActionListener listener = new WifiP2pManager.ActionListener() {
            @Override public void onSuccess() {
                discoverFailures = 0;
                callback.onStatus(preferFive
                        ? "Buscando Miracast. La lista se actualiza sola, sin cerrar la app."
                        : "Buscando televisores Miracast por Wi-Fi Direct…");
                requestPeers();
            }
            @Override public void onFailure(int reason) {
                requestPeers();
                discoverFailures++;
                if (reason == WifiP2pManager.BUSY || discoverFailures >= 2) {
                    if (discoverFailures >= 2) reopenChannel();
                    else main.postDelayed(discoverFallback, 1500);
                    return;
                }
                callback.onError("La búsqueda Miracast falló: " + failText(reason));
            }
        };
        try {
            manager.discoverPeers(channel, listener);
        } catch (SecurityException error) {
            callback.onError("Falta permiso de dispositivos cercanos para buscar Miracast.");
        } catch (RuntimeException error) {
            reopenChannel();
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
            emptyStreak++;
            if (emptyStreak < 4 && !lastPeers.isEmpty() && scanning) {
                callback.onPeers(lastPeers);
                return;
            }
        } else {
            emptyStreak = 0;
            lastPeers.clear();
            lastPeers.addAll(peers);
        }
        callback.onPeers(peers);
        if (scanning && !connecting) {
            if (peers.isEmpty()) {
                callback.onStatus("Buscando… Pon la tele en Screen Mirroring / Miracast. No es Google Cast.");
            } else {
                callback.onStatus("Encontrados " + peers.size() + " por Miracast / Wi-Fi Direct. Sigo buscando.");
            }
        }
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
                    if (state == WifiP2pManager.WIFI_P2P_DISCOVERY_STOPPED
                            && scanning && !connecting && System.currentTimeMillis() >= keepLinkUntil) {
                        main.removeCallbacks(discoverFallback);
                        main.postDelayed(discoverFallback, 800);
                    }
                } else if (WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION.equals(action)) {
                    NetworkInfo info = readNetwork(intent);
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
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);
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
                        if (linkTries < 10) {
                            linkTries++;
                            callback.onStatus("Enlace iniciado. Esperando la IP (" + linkTries + "/10)…");
                            main.postDelayed(new Runnable() {
                                @Override public void run() { readLink(); }
                            }, 800);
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
                Iface iface = findIface(owner && isIpv4(go) ? go : null);
                String local = null;
                String sink = null;
                if (owner && isIpv4(go)) local = go;
                if (!owner && isIpv4(go)) sink = go;
                if (local == null && iface != null) local = iface.ip;
                if (local == null) local = p2pAddressOnly();
                if (iface == null && local != null) iface = findIface(local);
                if (sink == null) sink = neighborIp(local, macs(group, peer.address));
                if (sink == null && local != null) sink = probe(iface, local, port);
                final String foundSink = sink;
                final String foundLocal = local == null ? p2pAddressOnly() : local;
                final Iface foundIface = iface;
                final String reason = explain(owner, go, foundLocal, group);
                main.post(new Runnable() {
                    @Override public void run() {
                        resolvingLink = false;
                        if (!connecting || target == null) return;
                        if (foundSink == null || foundLocal == null) {
                            if (linkTries < 10) {
                                linkTries++;
                                callback.onStatus("Enlace hecho. Buscando la IP del televisor (" + linkTries + "/10)…");
                                main.postDelayed(new Runnable() {
                                    @Override public void run() { readLink(); }
                                }, 1000);
                                return;
                            }
                            connecting = false;
                            callback.onError(reason);
                            return;
                        }
                        activeNetwork = foundIface == null ? null : foundIface.network;
                        activeLocal = foundLocal;
                        keepLinkUntil = System.currentTimeMillis() + 45000;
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

    private static String probe(final Iface iface, String local, final int port) {
        final String prefix = local.substring(0, local.lastIndexOf('.') + 1);
        int self;
        try {
            self = Integer.parseInt(local.substring(prefix.length()));
        } catch (Exception error) {
            return null;
        }
        final String[] found = new String[1];
        ArrayList<Thread> batch = new ArrayList<Thread>();
        for (int host = 1; host <= 24; host++) {
            if (host == self) continue;
            final String ip = prefix + host;
            Thread thread = new Thread(new Runnable() {
                @Override public void run() {
                    if (found[0] != null) return;
                    int alt = port == 7236 ? 7250 : 7236;
                    if (reachable(iface, ip, port) || reachable(iface, ip, alt)) {
                        synchronized (found) {
                            if (found[0] == null) found[0] = ip;
                        }
                    }
                }
            });
            batch.add(thread);
            thread.start();
            if (batch.size() == 8) {
                joinAll(batch);
                batch.clear();
                if (found[0] != null) return found[0];
            }
        }
        joinAll(batch);
        return found[0];
    }

    private static void joinAll(ArrayList<Thread> threads) {
        for (int i = 0; i < threads.size(); i++) {
            try {
                threads.get(i).join(500);
            } catch (InterruptedException ignored) {
            }
        }
    }

    private static boolean reachable(Iface iface, String host, int port) {
        Socket socket = null;
        try {
            if (iface != null && iface.network != null) {
                socket = iface.network.getSocketFactory().createSocket();
            } else {
                socket = new Socket();
            }
            if (iface != null && iface.ip != null) {
                try {
                    socket.bind(new InetSocketAddress(InetAddress.getByName(iface.ip), 0));
                } catch (Exception ignored) {
                }
            }
            socket.connect(new InetSocketAddress(host, port), 280);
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
