package com.espejotv.mirror;

import android.Manifest;
import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.hardware.display.DisplayManager;
import android.media.MediaRouter;
import android.media.projection.MediaProjectionManager;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Display;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.net.InetAddress;
import java.net.Socket;
import java.util.ArrayList;

public class MainActivity extends Activity {
    private static final int REQ_PERMS = 7;
    private static final int REQ_CAPTURE = 42;
    private static final String PREFS = "espejo";

    private static final int MODE_TCP = 0;
    private static final int MODE_DLNA = 1;
    private static final int MODE_WFD = 2;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ArrayList<NsdServiceInfo> resolveQueue = new ArrayList<NsdServiceInfo>();
    private final ArrayList<DirectHit> directs = new ArrayList<DirectHit>();
    private final ArrayList<MiracastFinder.Peer> peers = new ArrayList<MiracastFinder.Peer>();

    private SystemMirror systemMirror;
    private MiracastFinder finder;
    private MediaRouter router;
    private DisplayManager displayManager;
    private NsdManager nsd;
    private NsdManager.DiscoveryListener discovery;
    private WifiManager.WifiLock wifiLock;
    private WifiManager.MulticastLock multicast;
    private SharedPreferences prefs;
    private boolean resolving;
    private boolean discovering;
    private boolean polling;
    private final ArrayList<LanFinder.Hit> lanHits = new ArrayList<LanFinder.Hit>();
    private LanFinder lanFinder;
    private int pendingMode = MODE_TCP;
    private String pendingControl;
    private String pendingLocal;
    private String pendingHost;
    private int pendingPort = Protocol.DEFAULT_PORT;
    private boolean searching;

    private TextView statusTitle;
    private TextView statusDetail;
    private TextView networkLine;
    private TextView warningLine;
    private TextView emptyDevices;
    private TextView qualityHint;
    private LinearLayout deviceList;
    private LinearLayout directList;
    private LinearLayout castList;
    private TextView castHeader;
    private Switch switchPlain;
    private Switch switchKeep;
    private Switch switchFive;
    private EditText ipInput;
    private EditText portInput;
    private Button btnNitido;
    private Button btnFluido;
    private Button btnRate8;
    private Button btnRate14;
    private Button btnRate20;
    private Button btnFps30;
    private Button btnFps60;
    private Button btn1440;
    private Button btnRate4;
    private Button btnKey1;
    private Button btnKey2;
    private Switch switchHigh;
    private Switch switchLatency;
    private Switch switchRange;
    private TextView phoneIp;
    private TextView configValues;
    private TextView ipStatus;
    private Button btnRate30;
    private Button btnKey0;
    private Button btnProfBase;
    private Button btnProfMain;
    private Button btnProfHigh;
    private String stickyError;
    private long quietUntil;

    private final Runnable poll = new Runnable() {
        @Override
        public void run() {
            if (!polling) return;
            refreshStatus();
            refreshNetwork();
            handler.postDelayed(this, 1500);
        }
    };

    private final MediaRouter.Callback routeCallback = new MediaRouter.Callback() {
        @Override public void onRouteSelected(MediaRouter r, int type, MediaRouter.RouteInfo route) { scheduleDevices(); }
        @Override public void onRouteUnselected(MediaRouter r, int type, MediaRouter.RouteInfo route) { scheduleDevices(); }
        @Override public void onRouteAdded(MediaRouter r, MediaRouter.RouteInfo route) { scheduleDevices(); }
        @Override public void onRouteRemoved(MediaRouter r, MediaRouter.RouteInfo route) { scheduleDevices(); }
        @Override public void onRouteChanged(MediaRouter r, MediaRouter.RouteInfo route) { scheduleDevices(); }
        @Override public void onRouteGrouped(MediaRouter r, MediaRouter.RouteInfo route, MediaRouter.RouteGroup group, int index) {}
        @Override public void onRouteUngrouped(MediaRouter r, MediaRouter.RouteInfo route, MediaRouter.RouteGroup group) {}
        @Override public void onRouteVolumeChanged(MediaRouter r, MediaRouter.RouteInfo route) {}
        @Override public void onRoutePresentationDisplayChanged(MediaRouter r, MediaRouter.RouteInfo route) { scheduleDevices(); }
    };

    private final DisplayManager.DisplayListener displayListener = new DisplayManager.DisplayListener() {
        @Override public void onDisplayAdded(int displayId) { scheduleDevices(); }
        @Override public void onDisplayRemoved(int displayId) { scheduleDevices(); }
        @Override public void onDisplayChanged(int displayId) {}
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        systemMirror = new SystemMirror(this);
        finder = new MiracastFinder(this, new MiracastFinder.Callback() {
            @Override public void onStatus(final String message) {
                handler.post(new Runnable() {
                    @Override public void run() {
                        if (!StreamService.running) statusDetail.setText(message);
                    }
                });
            }

            @Override public void onPeers(final ArrayList<MiracastFinder.Peer> found) {
                handler.post(new Runnable() {
                    @Override public void run() {
                        peers.clear();
                        peers.addAll(found);
                        refreshDevices();
                    }
                });
            }

            @Override public void onLinked(final String sinkIp, final int rtspPort, final String localIp) {
                handler.post(new Runnable() {
                    @Override public void run() {
                        pendingMode = MODE_WFD;
                        pendingLocal = localIp;
                        statusTitle.setText("Enlace Miracast");
                        statusDetail.setText("Acepta la captura para enviar la imagen a " + sinkIp);
                        askCapture(sinkIp, rtspPort);
                    }
                });
            }

            @Override public void onError(final String message) {
                handler.post(new Runnable() {
                    @Override public void run() {
                        stickyError = message;
                        warningLine.setVisibility(View.VISIBLE);
                        warningLine.setText(message);
                        statusTitle.setText("Sin conexión");
                        statusDetail.setText(message);
                        toast(message);
                    }
                });
            }
        });
        router = (MediaRouter) getSystemService(Context.MEDIA_ROUTER_SERVICE);
        displayManager = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
        try {
            nsd = (NsdManager) getSystemService(Context.NSD_SERVICE);
        } catch (RuntimeException ignored) {
            nsd = null;
        }

        statusTitle = findViewById(R.id.statusTitle);
        statusDetail = findViewById(R.id.statusDetail);
        networkLine = findViewById(R.id.networkLine);
        warningLine = findViewById(R.id.warningLine);
        emptyDevices = findViewById(R.id.emptyDevices);
        qualityHint = findViewById(R.id.qualityHint);
        phoneIp = findViewById(R.id.phoneIp);
        deviceList = findViewById(R.id.deviceList);
        directList = findViewById(R.id.directList);
        castList = findViewById(R.id.castList);
        castHeader = findViewById(R.id.castHeader);
        switchPlain = findViewById(R.id.switchPlain);
        switchKeep = findViewById(R.id.switchKeep);
        switchFive = findViewById(R.id.switchFive);
        ipInput = findViewById(R.id.ipInput);
        portInput = findViewById(R.id.portInput);
        btnNitido = findViewById(R.id.btnNitido);
        btnFluido = findViewById(R.id.btnFluido);
        btnRate8 = findViewById(R.id.btnRate8);
        btnRate14 = findViewById(R.id.btnRate14);
        btnRate20 = findViewById(R.id.btnRate20);
        btnFps30 = findViewById(R.id.btnFps30);
        btnFps60 = findViewById(R.id.btnFps60);
        btn1440 = findViewById(R.id.btn1440);
        btnRate4 = findViewById(R.id.btnRate4);
        btnKey1 = findViewById(R.id.btnKey1);
        btnKey2 = findViewById(R.id.btnKey2);
        switchHigh = findViewById(R.id.switchHigh);
        switchLatency = findViewById(R.id.switchLatency);
        switchRange = findViewById(R.id.switchRange);
        configValues = findViewById(R.id.configValues);
        ipStatus = findViewById(R.id.ipStatus);
        btnRate30 = findViewById(R.id.btnRate30);
        btnKey0 = findViewById(R.id.btnKey0);
        btnProfBase = findViewById(R.id.btnProfBase);
        btnProfMain = findViewById(R.id.btnProfMain);
        btnProfHigh = findViewById(R.id.btnProfHigh);

        findViewById(R.id.btnSystem).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { openSystemCast(); }
        });
        findViewById(R.id.btnScan).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { beginScan(); }
        });
        findViewById(R.id.btnDisconnect).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { disconnectMirror(); }
        });
        findViewById(R.id.btnConnectIp).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { connectTypedIp(); }
        });
        findViewById(R.id.btnStopStream).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                startService(StreamService.stopIntent(MainActivity.this));
                toast("Deteniendo transmisión…");
            }
        });
        findViewById(R.id.btnReceiver).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                startActivity(new Intent(MainActivity.this, ReceiverActivity.class));
            }
        });
        findViewById(R.id.btnChart).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                startActivity(new Intent(MainActivity.this, SharpnessActivity.class));
            }
        });
        btnNitido.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { setImage(1920, bitrate(), fps()); }
        });
        btnFluido.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { setImage(1280, bitrate(), fps()); }
        });
        btn1440.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { setImage(2560, bitrate(), fps()); }
        });
        btnRate4.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { setImage(longSide(), 4_000_000, fps()); }
        });
        btnRate8.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { setImage(longSide(), 8_000_000, fps()); }
        });
        btnRate14.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { setImage(longSide(), 14_000_000, fps()); }
        });
        btnRate20.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { setImage(longSide(), 20_000_000, fps()); }
        });
        btnFps30.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { setImage(longSide(), bitrate(), 30); }
        });
        btnFps60.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { setImage(longSide(), bitrate(), 60); }
        });
        btnKey1.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { setGop(1); }
        });
        btnKey2.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { setGop(2); }
        });
        btnKey0.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { setGop(0); }
        });
        btnRate30.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { setImage(longSide(), 30_000_000, fps()); }
        });
        btnProfBase.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { setProfile(0); }
        });
        btnProfMain.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { setProfile(1); }
        });
        btnProfHigh.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { setProfile(2); }
        });
        switchHigh.setChecked(prefs.getInt("profile", prefs.getBoolean("high", true) ? 2 : 0) >= 2);
        switchHigh.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(android.widget.CompoundButton button, boolean checked) {
                if (checked && profile() >= 2) return;
                if (!checked && profile() < 2) return;
                setProfile(checked ? 2 : 0);
            }
        });
        switchLatency.setChecked(prefs.getBoolean("lowlat", true));
        switchLatency.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(android.widget.CompoundButton button, boolean checked) {
                prefs.edit().putBoolean("lowlat", checked).apply();
                paintImage();
            }
        });
        switchRange.setChecked(prefs.getBoolean("fullrange", true));
        switchRange.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(android.widget.CompoundButton button, boolean checked) {
                prefs.edit().putBoolean("fullrange", checked).apply();
                paintImage();
            }
        });
        if (!prefs.contains("longSide")) setImage(1920, 14_000_000, 30);
        else paintImage();
        lanFinder = new LanFinder(this, new LanFinder.Callback() {
            @Override public void onHit(final LanFinder.Hit hit) {
                handler.post(new Runnable() {
                    @Override public void run() { addLanHit(hit); }
                });
            }
            @Override public void onStatus(final String message) {
                handler.post(new Runnable() {
                    @Override public void run() {
                        if (!StreamService.running && !MiracastService.running) statusDetail.setText(message);
                    }
                });
            }
        });
        switchPlain.setChecked(prefs.getBoolean("plain", true));
        switchKeep.setChecked(prefs.getBoolean("keep", true));
        switchFive.setChecked(prefs.getBoolean("five", true));
        applySearchSettings();
        paintImage();
        switchPlain.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(android.widget.CompoundButton button, boolean checked) {
                prefs.edit().putBoolean("plain", checked).apply();
                applySearchSettings();
                finder.rescan();
                paintImage();
            }
        });
        switchKeep.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(android.widget.CompoundButton button, boolean checked) {
                prefs.edit().putBoolean("keep", checked).apply();
                handler.removeCallbacks(rescan);
                if (checked && hasScanPermission()) handler.postDelayed(rescan, 4000);
                paintImage();
            }
        });
        switchFive.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(android.widget.CompoundButton button, boolean checked) {
                prefs.edit().putBoolean("five", checked).apply();
                applySearchSettings();
                finder.rescan();
                paintImage();
            }
        });
        holdWifi();
    }

    private final Runnable rescan = new Runnable() {
        @Override public void run() {
            if (!prefs.getBoolean("keep", true)) return;
            if (quiet() || StreamService.running || MiracastService.running) {
                handler.postDelayed(this, 4000);
                return;
            }
            if (finder != null) finder.poke();
            systemMirror.startScan();
            if (lanFinder != null) lanFinder.start();
            if (!discovering) startDiscovery();
            handler.postDelayed(this, 8000);
        }
    };

    private void applySearchSettings() {
        finder.setShowPlain(switchPlain.isChecked());
        finder.setPreferFive(switchFive.isChecked());
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (displayManager != null) displayManager.registerDisplayListener(displayListener, handler);
        if (router != null) {
            try {
                router.addCallback(MediaRouter.ROUTE_TYPE_LIVE_VIDEO, routeCallback);
            } catch (Exception ignored) {
            }
        }
        polling = true;
        handler.post(poll);
        if (!quiet() && !StreamService.running && !MiracastService.running && hasScanPermission()) beginScan();
        refreshDevices();
    }

    @Override
    protected void onStop() {
        polling = false;
        handler.removeCallbacks(poll);
        handler.removeCallbacks(rescan);
        if (router != null) router.removeCallback(routeCallback);
        if (displayManager != null) displayManager.unregisterDisplayListener(displayListener);
        boolean hold = quiet() || (finder != null && finder.holdGroup()) || StreamService.running || MiracastService.running;
        if (!hold) {
            systemMirror.stopScan();
            if (finder != null) finder.stop();
            if (lanFinder != null) lanFinder.stop();
            searching = false;
        }
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        stopDiscovery();
        if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        if (multicast != null && multicast.isHeld()) multicast.release();
        if (finder != null) finder.release();
        super.onDestroy();
    }

    private void holdWifi() {
        try {
            WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wifi == null) return;
            int mode = Build.VERSION.SDK_INT >= 29
                    ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                    : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
            wifiLock = wifi.createWifiLock(mode, "espejotv:ui");
            wifiLock.setReferenceCounted(false);
            wifiLock.acquire();
            multicast = wifi.createMulticastLock("espejotv:find");
            multicast.setReferenceCounted(false);
            multicast.acquire();
        } catch (RuntimeException ignored) {
        }
    }

    private void setImage(int side, int rate, int frames) {
        prefs.edit().putInt("longSide", side).putInt("bitrate", rate).putInt("fps", frames)
                .putBoolean("nitido", side >= 1920 && rate >= 14_000_000).apply();
        paintImage();
    }

    private void setGop(int seconds) {
        prefs.edit().putInt("gop", seconds).apply();
        paintImage();
    }

    private void setProfile(int profile) {
        prefs.edit().putInt("profile", profile).putBoolean("high", profile >= 2).apply();
        paintImage();
    }

    private int longSide() { return prefs.getInt("longSide", 1920); }
    private int bitrate() { return prefs.getInt("bitrate", 14_000_000); }
    private int fps() { return prefs.getInt("fps", 30); }
    private int gop() { return prefs.getInt("gop", 1); }
    private int profile() { return prefs.getInt("profile", prefs.getBoolean("high", true) ? 2 : 0); }
    private boolean lowLat() { return prefs.getBoolean("lowlat", true); }
    private boolean fullRange() { return prefs.getBoolean("fullrange", true); }

    private boolean quiet() {
        return System.currentTimeMillis() < quietUntil || (finder != null && finder.isConnecting());
    }

    private void paintImage() {
        int side = longSide();
        int rate = bitrate();
        int frames = fps();
        int key = gop();
        int profile = profile();
        boolean low = lowLat();
        boolean range = fullRange();
        mark(btnFluido, side <= 1280);
        mark(btnNitido, side >= 1600 && side < 2500);
        mark(btn1440, side >= 2500);
        mark(btnRate4, rate <= 4_000_000);
        mark(btnRate8, rate == 8_000_000);
        mark(btnRate14, rate == 14_000_000);
        mark(btnRate20, rate == 20_000_000);
        mark(btnRate30, rate >= 30_000_000);
        mark(btnFps30, frames != 60);
        mark(btnFps60, frames == 60);
        mark(btnKey0, key <= 0);
        mark(btnKey1, key == 1);
        mark(btnKey2, key >= 2);
        mark(btnProfBase, profile <= 0);
        mark(btnProfMain, profile == 1);
        mark(btnProfHigh, profile >= 2);
        if (switchHigh.isChecked() != (profile >= 2)) switchHigh.setChecked(profile >= 2);
        String label = side >= 2500 ? "1440p" : side <= 1280 ? "720p" : "1080p";
        String prof = profile <= 0 ? "Baseline" : profile == 1 ? "Main" : "High";
        String keyText = key <= 0 ? "cada fotograma" : "cada " + key + " s";
        configValues.setText("Configuración en uso\n"
                + "Resolución: " + label + " (lado largo " + side + " px)\n"
                + "Bitrate: " + (rate / 1_000_000) + " Mb/s constantes\n"
                + "Fotogramas: " + frames + " fps\n"
                + "Fotograma clave: " + keyText + "\n"
                + "Perfil H.264: " + prof + "\n"
                + "Baja latencia: " + (low ? "sí, sin fotogramas B" : "no") + "\n"
                + "Rango de color: " + (range ? "completo" : "limitado") + "\n"
                + "Búsqueda continua: " + (switchKeep.isChecked() ? "sí, se repite sola" : "no") + "\n"
                + "Equipos sin marca Miracast: " + (switchPlain.isChecked() ? "sí" : "no") + "\n"
                + "Preferir 5 GHz al enlazar: " + (switchFive.isChecked() ? "sí" : "no"));
        qualityHint.setText("Al conectar se envía exactamente esto: " + label + " · "
                + (rate / 1_000_000) + " Mb/s · " + frames + " fps · " + prof + ".");
    }

    private void mark(Button button, boolean on) {
        button.setBackgroundResource(on ? R.drawable.bg_chip_on : R.drawable.bg_btn_secondary);
        button.setTextColor(getColor(on ? R.color.ink : R.color.fg));
    }

    private void restartLan() {
        if (lanFinder == null) return;
        lanFinder.stop();
        lanFinder.start();
    }

    private void addLanHit(LanFinder.Hit hit) {
        for (int i = 0; i < lanHits.size(); i++) {
            LanFinder.Hit old = lanHits.get(i);
            if (old.host.equals(hit.host) && old.kind.equals(hit.kind)) {
                lanHits.set(i, hit);
                refreshDevices();
                return;
            }
        }
        lanHits.add(hit);
        refreshDevices();
    }

    private void setNitido(boolean nitido) {
        prefs.edit().putBoolean("nitido", nitido).apply();
        btnNitido.setBackgroundResource(nitido ? R.drawable.bg_chip_on : R.drawable.bg_btn_secondary);
        btnFluido.setBackgroundResource(nitido ? R.drawable.bg_btn_secondary : R.drawable.bg_chip_on);
        btnNitido.setTextColor(getColor(nitido ? R.color.ink : R.color.fg));
        btnFluido.setTextColor(getColor(nitido ? R.color.fg : R.color.ink));
        qualityHint.setText(nitido
                ? "Nítido: lado largo a 1080p, unos 14 Mb/s, perfil High, rango completo, sin fotogramas B. 30 fps para que cada fotograma lleve más detalle. No hay cola: el televisor pinta en cuanto llega."
                : "Compatible: 720p y unos 8 Mb/s si la Wi-Fi va justa. La latencia es la misma; solo baja la resolución.");
    }

    private boolean nitido() {
        return prefs.getBoolean("nitido", true);
    }

    private void scheduleDevices() {
        handler.post(new Runnable() {
            @Override public void run() {
                refreshDevices();
                refreshStatus();
            }
        });
    }

    private void beginScan() {
        if (!hasScanPermission()) {
            requestScanPermission();
            return;
        }
        if (finder != null && finder.isConnecting()) {
            toast("Hay una conexión Miracast en curso.");
            return;
        }
        stickyError = null;
        StreamService.statusText = "";
        MiracastService.statusText = "";
        searching = true;
        systemMirror.startScan();
        if (!discovering) startDiscovery();
        applySearchSettings();
        finder.start();
        if (lanFinder != null) lanFinder.start();
        handler.removeCallbacks(rescan);
        if (switchKeep.isChecked()) handler.postDelayed(rescan, 8000);
        refreshDevices();
        statusTitle.setText("Buscando");
        statusDetail.setText("Buscando otra vez por Miracast y por la Wi-Fi. Los televisores nuevos aparecen sin cerrar la app.");
    }

    private boolean hasScanPermission() {
        if (Build.VERSION.SDK_INT >= 33) {
            return checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES) == PackageManager.PERMISSION_GRANTED;
        }
        return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    private void requestScanPermission() {
        ArrayList<String> needed = new ArrayList<String>();
        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.NEARBY_WIFI_DEVICES);
            }
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.POST_NOTIFICATIONS);
            }
        }
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.ACCESS_FINE_LOCATION);
        }
        if (needed.isEmpty()) return;
        requestPermissions(needed.toArray(new String[needed.size()]), REQ_PERMS);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_PERMS && hasScanPermission()) beginScan();
    }

    private void refreshDevices() {
        deviceList.removeAllViews();
        int shown = 0;
        for (int i = 0; i < peers.size(); i++) {
            final MiracastFinder.Peer peer = peers.get(i);
            addRow(deviceList, peer.name, peer.detail, "Conectar", new View.OnClickListener() {
                @Override public void onClick(View v) { connectPeer(peer); }
            });
            shown++;
        }
        SystemMirror.Snapshot snap = systemMirror.snapshot();
        for (int i = 0; i < snap.devices.size(); i++) {
            final SystemMirror.WfdDevice device = snap.devices.get(i);
            if (knownPeer(device.address)) continue;
            String detail = device.available ? "Miracast del sistema" : "Miracast ocupado";
            addRow(deviceList, device.name, detail, "Conectar", new View.OnClickListener() {
                @Override public void onClick(View v) { connectWfd(device); }
            });
            shown++;
        }
        emptyDevices.setVisibility(shown == 0 ? View.VISIBLE : View.GONE);

        castList.removeAllViews();
        int castShown = 0;
        if (router != null) {
            MediaRouter.RouteInfo fallback = router.getDefaultRoute();
            for (int i = 0; i < router.getRouteCount(); i++) {
                final MediaRouter.RouteInfo route = router.getRouteAt(i);
                if (route == null || route == fallback) continue;
                if ((route.getSupportedTypes() & MediaRouter.ROUTE_TYPE_LIVE_VIDEO) == 0) continue;
                if (route.getPlaybackType() == MediaRouter.RouteInfo.PLAYBACK_TYPE_LOCAL
                        && route.getPresentationDisplay() == null) continue;
                CharSequence name = route.getName(this);
                CharSequence description = route.getDescription();
                String detail = description == null ? "Google Cast" : description.toString();
                if (route.isConnecting()) detail = "Conectando…";
                addRow(castList, name == null ? "Pantalla" : name.toString(), detail, "Conectar", new View.OnClickListener() {
                    @Override public void onClick(View v) { connectRoute(route); }
                });
                castShown++;
            }
        }
        castHeader.setVisibility(castShown == 0 ? View.GONE : View.VISIBLE);

        directList.removeAllViews();
        for (int i = 0; i < lanHits.size(); i++) {
            final LanFinder.Hit hit = lanHits.get(i);
            String detail = "espejo".equals(hit.kind)
                    ? hit.host + ":" + hit.port + " · receptor Espejo TV"
                    : "dlna".equals(hit.kind)
                    ? hit.host + " · televisor DLNA de esta Wi-Fi"
                    : hit.host + " · no acepta imagen directa";
            String action = "dial".equals(hit.kind) ? "Info" : "Enviar";
            addRow(directList, hit.name, detail, action, new View.OnClickListener() {
                @Override public void onClick(View v) { connectLan(hit); }
            });
        }
        for (int i = 0; i < directs.size(); i++) {
            final DirectHit hit = directs.get(i);
            addRow(directList, hit.name, hit.host + ":" + hit.port, "Enviar", new View.OnClickListener() {
                @Override public void onClick(View v) {
                    pendingMode = MODE_TCP;
                    askCapture(hit.host, hit.port);
                }
            });
        }
    }

    private void connectLan(LanFinder.Hit hit) {
        if ("dial".equals(hit.kind)) {
            toast(hit.name + " está en la red, pero no recibe la imagen. Instala Espejo TV en el televisor o usa su IP de receptor.");
            return;
        }
        if ("dlna".equals(hit.kind)) {
            pendingMode = MODE_DLNA;
            pendingControl = hit.control;
            askCapture(hit.host, 47911);
            return;
        }
        pendingMode = MODE_TCP;
        askCapture(hit.host, hit.port);
    }

    private void addRow(LinearLayout parent, String name, String detail, String action, View.OnClickListener click) {
        View row = getLayoutInflater().inflate(R.layout.item_device, parent, false);
        TextView nameView = row.findViewById(R.id.deviceName);
        TextView detailView = row.findViewById(R.id.deviceDetail);
        Button button = row.findViewById(R.id.deviceAction);
        nameView.setText(name);
        detailView.setText(detail);
        button.setText(action);
        button.setOnClickListener(click);
        parent.addView(row);
    }

    private boolean knownPeer(String address) {
        if (address == null || address.length() == 0) return false;
        for (int i = 0; i < peers.size(); i++) {
            if (address.equalsIgnoreCase(peers.get(i).address)) return true;
        }
        return false;
    }

    private void connectPeer(MiracastFinder.Peer peer) {
        handler.removeCallbacks(rescan);
        finder.connect(peer);
        statusTitle.setText("Conectando Miracast");
        statusDetail.setText(peer.name + " · enlace Wi-Fi Direct. Acepta la invitación en la tele si sale.");
        toast("Conectando con " + peer.name);
    }

    private void connectWfd(SystemMirror.WfdDevice device) {
        boolean ok = systemMirror.connect(device.address);
        if (ok) {
            toast("Conectando con " + device.name + "…");
            statusTitle.setText("Conectando");
            statusDetail.setText(device.name);
        } else {
            toast("Este Android no abre la sesión Miracast desde la app. Sigo por Wi-Fi Direct.");
            MiracastFinder.Peer peer = new MiracastFinder.Peer(device.name, device.address, "Miracast del sistema", true, 7236);
            finder.connect(peer);
            statusTitle.setText("Conectando Miracast");
            statusDetail.setText(device.name + " · enlace Wi-Fi Direct.");
        }
    }

    private void connectRoute(MediaRouter.RouteInfo route) {
        try {
            router.selectRoute(MediaRouter.ROUTE_TYPE_LIVE_VIDEO, route);
            toast("Conectando…");
        } catch (Exception error) {
            toast("No pude seleccionar esa pantalla.");
        }
    }

    private void disconnectMirror() {
        boolean ok = systemMirror.disconnect();
        if (finder != null) finder.disconnect();
        if (router != null) {
            MediaRouter.RouteInfo fallback = router.getDefaultRoute();
            if (fallback != null) {
                try {
                    router.selectRoute(MediaRouter.ROUTE_TYPE_LIVE_VIDEO, fallback);
                } catch (Exception ignored) {
                }
            }
        }
        toast(ok ? "Se pidió desconectar." : "Si sigue en la tele, corta la proyección desde el ajuste del sistema.");
        refreshStatus();
    }

    private void refreshStatus() {
        SystemMirror.Snapshot snap = systemMirror.snapshot();
        String external = externalDisplayName();
        if (MiracastService.running) {
            statusTitle.setText("Miracast");
            statusDetail.setText(MiracastService.statusText);
            return;
        }
        if (StreamService.running) {
            statusTitle.setText("Transmisión directa");
            statusDetail.setText(StreamService.statusText);
            return;
        }
        if (snap.activeState == SystemMirror.DISPLAY_CONNECTED && snap.activeName != null) {
            statusTitle.setText("Miracast conectado");
            statusDetail.setText(snap.activeName + " · codificador de hardware, sin recodificar");
            return;
        }
        if (snap.activeState == SystemMirror.DISPLAY_CONNECTING) {
            statusTitle.setText("Conectando Miracast");
            statusDetail.setText(snap.activeName == null ? "El televisor está aceptando la señal." : snap.activeName);
            return;
        }
        if (external != null) {
            statusTitle.setText("Pantalla externa activa");
            statusDetail.setText(external);
            return;
        }
        if (StreamService.statusText != null && StreamService.statusText.length() > 0) {
            statusTitle.setText("Sin conexión");
            statusDetail.setText(StreamService.statusText);
            return;
        }
        if (MiracastService.statusText != null && MiracastService.statusText.length() > 0) {
            statusTitle.setText("Sin conexión");
            statusDetail.setText(MiracastService.statusText);
            return;
        }
        if (searching) {
            statusTitle.setText("Buscando");
            return;
        }
        statusTitle.setText("Sin conexión");
        if (snap.featureState == SystemMirror.FEATURE_UNAVAILABLE) {
            statusDetail.setText("Este móvil no anuncia Miracast al sistema. La búsqueda de arriba sigue siendo Wi-Fi Direct: pon la tele en Screen Mirroring.");
        } else if (snap.blockedReason != null && snap.devices.isEmpty()) {
            statusDetail.setText(snap.blockedReason + " Pulsa «Abrir proyección del sistema»: es el mismo codificador, sin pasar la imagen por la app.");
        } else {
            statusDetail.setText("Pon el televisor en Screen Mirroring y pulsa buscar. Esa lista es Miracast, no Google Cast.");
        }
    }

    private String externalDisplayName() {
        if (displayManager == null) return null;
        Display[] displays = displayManager.getDisplays();
        for (int i = 0; i < displays.length; i++) {
            Display display = displays[i];
            if (display.getDisplayId() == Display.DEFAULT_DISPLAY) continue;
            if ((display.getFlags() & Display.FLAG_PRESENTATION) == 0) continue;
            String name = display.getName();
            if (name == null || name.length() == 0) name = "Pantalla " + display.getDisplayId();
            return name;
        }
        return null;
    }

    private void refreshNetwork() {
        NetInfo.State net = NetInfo.read(this);
        StringBuilder line = new StringBuilder();
        if (net.ssid.length() > 0) {
            line.append("Wi-Fi ").append(net.ssid);
        } else if (net.wifiOn) {
            line.append("Wi-Fi conectada");
        } else {
            line.append("Wi-Fi apagada");
        }
        if (net.frequencyMhz > 0) {
            line.append(" · ").append(net.frequencyMhz).append(" MHz");
            if (net.frequencyMhz < 3000) line.append(" (mejor 5 GHz)");
        }
        String mine = LanFinder.lanIpv4();
        if (mine != null) {
            line.append(" · este móvil ").append(mine);
            phoneIp.setText("IP de este móvil: " + mine + " · puerto del receptor " + Protocol.DEFAULT_PORT);
        } else {
            phoneIp.setText("Este móvil no tiene IP de Wi-Fi.");
        }
        networkLine.setText(line.toString());
        if (net.vpn) {
            warningLine.setVisibility(View.VISIBLE);
            warningLine.setText("Hay una VPN activa. Miracast y la transmisión directa suelen fallar hasta que la apagues.");
        } else if (!net.wifiOn) {
            warningLine.setVisibility(View.VISIBLE);
            warningLine.setText("Activa la Wi-Fi y pon el móvil en la misma red que el televisor.");
        } else if (!hasScanPermission()) {
            warningLine.setVisibility(View.VISIBLE);
            warningLine.setText("Para buscar pantallas, Android pide permiso de dispositivos cercanos o ubicación. No se guarda tu posición.");
        } else if (stickyError != null) {
            warningLine.setVisibility(View.VISIBLE);
            warningLine.setText(stickyError);
        } else {
            warningLine.setVisibility(View.GONE);
        }
    }

    private void openSystemCast() {
        String[] actions = new String[] {
                "android.settings.CAST_SETTINGS",
                "android.settings.WIFI_DISPLAY_SETTINGS"
        };
        for (int i = 0; i < actions.length; i++) {
            try {
                Intent intent = new Intent(actions[i]);
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(intent);
                return;
            } catch (Exception ignored) {
            }
        }
        String[][] components = new String[][] {
                {"com.android.settings", "com.android.settings.Settings$WifiDisplaySettingsActivity"},
                {"com.android.settings", "com.android.settings.Settings$CastSettingsActivity"}
        };
        for (int i = 0; i < components.length; i++) {
            try {
                Intent intent = new Intent();
                intent.setComponent(new ComponentName(components[i][0], components[i][1]));
                startActivity(intent);
                return;
            } catch (Exception ignored) {
            }
        }
        if (Build.VERSION.SDK_INT >= 34) {
            try {
                android.media.MediaRouter2.getInstance(this).showSystemOutputSwitcher();
                return;
            } catch (Exception ignored) {
            }
        }
        try {
            startActivity(new Intent(Settings.ACTION_WIFI_SETTINGS));
        } catch (Exception error) {
            toast("No encontré el ajuste de proyección en este móvil.");
        }
    }

    private void connectTypedIp() {
        String raw = ipInput.getText().toString().trim();
        int port = Protocol.DEFAULT_PORT;
        String portText = portInput.getText().toString().trim();
        if (portText.length() > 0) {
            try {
                port = Integer.parseInt(portText);
            } catch (Exception ignored) {
            }
        }
        int colon = raw.lastIndexOf(':');
        if (colon > 0 && raw.indexOf(':') == colon) {
            try {
                port = Integer.parseInt(raw.substring(colon + 1).trim());
                raw = raw.substring(0, colon).trim();
            } catch (Exception ignored) {
            }
        }
        if (!looksLikeIpv4(raw) || port < 1 || port > 65535) {
            toast("Escribe la IP del receptor, por ejemplo 192.168.1.23 o 192.168.1.23:47910");
            return;
        }
        final String host = raw;
        final int portFinal = port;
        statusTitle.setText("Comprobando IP");
        statusDetail.setText("Probando " + host + ":" + portFinal + " por la Wi-Fi…");
        ipStatus.setText("Probando " + host + ":" + portFinal + "…");
        new Thread(new Runnable() {
            @Override public void run() {
                String error = null;
                Socket socket = null;
                try {
                    socket = LanRoute.open(MainActivity.this, host, portFinal, 2500);
                } catch (Exception failure) {
                    error = ipError(failure, host, portFinal);
                } finally {
                    if (socket != null) {
                        try {
                            socket.close();
                        } catch (Exception ignored) {
                        }
                    }
                }
                final String problem = error;
                handler.post(new Runnable() {
                    @Override public void run() {
                        if (problem != null) {
                            stickyError = problem;
                            warningLine.setVisibility(View.VISIBLE);
                            warningLine.setText(problem);
                            statusTitle.setText("Sin conexión");
                            statusDetail.setText(problem);
                            ipStatus.setText(problem);
                            toast(problem);
                            return;
                        }
                        stickyError = null;
                        ipStatus.setText("El puerto " + host + ":" + portFinal + " responde. Acepta la captura de pantalla.");
                        pendingMode = MODE_TCP;
                        pendingControl = null;
                        askCapture(host, portFinal);
                    }
                });
            }
        }, "espejo-probe").start();
    }

    private static String ipError(Exception error, String host, int port) {
        String message = error.getMessage() == null ? "" : error.getMessage().toLowerCase();
        String where = host + ":" + port;
        if (message.contains("refused") || message.contains("econnrefused")) {
            return "Nada escucha en " + where + ". En el televisor abre Espejo TV y pulsa «Usar este aparato como televisor», luego copia esa IP y ese puerto.";
        }
        if (message.contains("timed out") || message.contains("timeout")) {
            return "Sin respuesta de " + where + ". Tiene que ser la IP del televisor, en la misma Wi-Fi, con el receptor abierto y la VPN apagada.";
        }
        if (message.contains("unreachable") || message.contains("no route")) {
            return "No hay ruta hasta " + where + ". No es una IP de esta Wi-Fi.";
        }
        return "No pude abrir " + where + ". " + (error.getMessage() == null ? "Revisa la IP." : error.getMessage());
    }

    private static boolean looksLikeIpv4(String host) {
        String[] parts = host.split("\\.");
        if (parts.length != 4) return false;
        for (int i = 0; i < 4; i++) {
            try {
                int n = Integer.parseInt(parts[i]);
                if (n < 0 || n > 255) return false;
            } catch (Exception error) {
                return false;
            }
        }
        return true;
    }

    private void askCapture(String host, int port) {
        pendingHost = host;
        pendingPort = port;
        MediaProjectionManager manager = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        if (manager == null) {
            toast("Este Android no permite capturar la pantalla.");
            return;
        }
        startActivityForResult(manager.createScreenCaptureIntent(), REQ_CAPTURE);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_CAPTURE) return;
        if (resultCode != RESULT_OK || data == null || pendingHost == null) {
            toast("Captura cancelada.");
            return;
        }
        Intent copy = new Intent(data);
        quietUntil = System.currentTimeMillis() + 20000;
        boolean high = profile() >= 2;
        if (pendingMode == MODE_WFD) {
            Intent service = new Intent(this, MiracastService.class);
            service.putExtra(MiracastService.EXTRA_CODE, resultCode);
            service.putExtra(MiracastService.EXTRA_DATA, copy);
            service.putExtra(MiracastService.EXTRA_SINK, pendingHost);
            service.putExtra(MiracastService.EXTRA_PORT, pendingPort);
            service.putExtra(MiracastService.EXTRA_LOCAL, pendingLocal == null ? LanFinder.lanIpv4() : pendingLocal);
            service.putExtra(MiracastService.EXTRA_NITIDO, high);
            service.putExtra(StreamService.EXTRA_LONG, longSide());
            service.putExtra(StreamService.EXTRA_BITRATE, bitrate());
            service.putExtra(StreamService.EXTRA_FPS, fps());
            service.putExtra(StreamService.EXTRA_GOP, gop());
            service.putExtra(StreamService.EXTRA_PROFILE, profile());
            service.putExtra(StreamService.EXTRA_LOWLAT, lowLat());
            service.putExtra(StreamService.EXTRA_RANGE, fullRange());
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(service);
            else startService(service);
            toast("Enviando Miracast a " + pendingHost);
            return;
        }
        Intent service = new Intent(this, StreamService.class);
        service.putExtra(StreamService.EXTRA_CODE, resultCode);
        service.putExtra(StreamService.EXTRA_DATA, copy);
        service.putExtra(StreamService.EXTRA_HOST, pendingHost);
        service.putExtra(StreamService.EXTRA_PORT, pendingPort);
        service.putExtra(StreamService.EXTRA_NITIDO, high && longSide() >= 1600);
        service.putExtra(StreamService.EXTRA_MODE, pendingMode == MODE_DLNA ? StreamService.MODE_DLNA : StreamService.MODE_TCP);
        service.putExtra(StreamService.EXTRA_CONTROL, pendingControl);
        service.putExtra(StreamService.EXTRA_LONG, longSide());
        service.putExtra(StreamService.EXTRA_BITRATE, bitrate());
        service.putExtra(StreamService.EXTRA_FPS, fps());
        service.putExtra(StreamService.EXTRA_GOP, gop());
        service.putExtra(StreamService.EXTRA_PROFILE, profile());
        service.putExtra(StreamService.EXTRA_LOWLAT, lowLat());
        service.putExtra(StreamService.EXTRA_RANGE, fullRange());
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(service);
        else startService(service);
        toast("Conectando con " + pendingHost + ":" + pendingPort);
    }

    private void startDiscovery() {
        if (nsd == null || discovering) return;
        discovery = new NsdManager.DiscoveryListener() {
            @Override public void onDiscoveryStarted(String serviceType) {}
            @Override public void onDiscoveryStopped(String serviceType) { discovering = false; }
            @Override public void onStartDiscoveryFailed(String serviceType, int errorCode) { discovering = false; }
            @Override public void onStopDiscoveryFailed(String serviceType, int errorCode) {}

            @Override
            public void onServiceFound(NsdServiceInfo serviceInfo) {
                synchronized (resolveQueue) {
                    resolveQueue.add(serviceInfo);
                }
                handler.post(new Runnable() {
                    @Override public void run() { drainResolve(); }
                });
            }

            @Override
            public void onServiceLost(NsdServiceInfo serviceInfo) {
                final String name = serviceInfo.getServiceName();
                handler.post(new Runnable() {
                    @Override public void run() {
                        for (int i = directs.size() - 1; i >= 0; i--) {
                            if (directs.get(i).name.equals(name)) directs.remove(i);
                        }
                        refreshDevices();
                    }
                });
            }
        };
        try {
            nsd.discoverServices("_espejotv._tcp.", NsdManager.PROTOCOL_DNS_SD, discovery);
            discovering = true;
        } catch (Exception ignored) {
            discovering = false;
        }
    }

    private void stopDiscovery() {
        if (nsd != null && discovery != null && discovering) {
            try {
                nsd.stopServiceDiscovery(discovery);
            } catch (Exception ignored) {
            }
        }
        discovering = false;
        discovery = null;
    }

    private void drainResolve() {
        if (resolving || nsd == null) return;
        final NsdServiceInfo next;
        synchronized (resolveQueue) {
            if (resolveQueue.isEmpty()) return;
            next = resolveQueue.remove(0);
        }
        resolving = true;
        try {
            nsd.resolveService(next, new NsdManager.ResolveListener() {
                @Override
                public void onResolveFailed(NsdServiceInfo serviceInfo, int errorCode) {
                    handler.post(new Runnable() {
                        @Override public void run() {
                            resolving = false;
                            drainResolve();
                        }
                    });
                }

                @Override
                public void onServiceResolved(NsdServiceInfo serviceInfo) {
                    final String host = hostOf(serviceInfo);
                    final int port = serviceInfo.getPort();
                    final String name = serviceInfo.getServiceName() == null ? "Espejo TV" : serviceInfo.getServiceName();
                    handler.post(new Runnable() {
                        @Override public void run() {
                            resolving = false;
                            if (host != null) {
                                upsertDirect(name, host, port);
                                if (ipInput.getText().length() == 0) ipInput.setText(host);
                                portInput.setText(String.valueOf(port));
                            }
                            drainResolve();
                        }
                    });
                }
            });
        } catch (Exception error) {
            resolving = false;
        }
    }

    private void upsertDirect(String name, String host, int port) {
        for (int i = 0; i < directs.size(); i++) {
            DirectHit hit = directs.get(i);
            if (hit.host.equals(host) && hit.port == port) {
                hit.name = name;
                refreshDevices();
                return;
            }
        }
        DirectHit hit = new DirectHit();
        hit.name = name;
        hit.host = host;
        hit.port = port;
        directs.add(hit);
        refreshDevices();
    }

    private static String hostOf(NsdServiceInfo info) {
        InetAddress host = info.getHost();
        if (host != null) return host.getHostAddress();
        if (Build.VERSION.SDK_INT >= 34) {
            java.util.List<InetAddress> addresses = info.getHostAddresses();
            if (addresses != null) {
                for (int i = 0; i < addresses.size(); i++) {
                    InetAddress address = addresses.get(i);
                    if (address instanceof java.net.Inet4Address) return address.getHostAddress();
                }
            }
        }
        return null;
    }

    private void toast(String text) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show();
    }

    private static final class DirectHit {
        String name;
        String host;
        int port;
    }
}
