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
import android.widget.TextView;
import android.widget.Toast;

import java.net.InetAddress;
import java.util.ArrayList;

public class MainActivity extends Activity {
    private static final int REQ_PERMS = 7;
    private static final int REQ_CAPTURE = 42;
    private static final String PREFS = "espejo";

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ArrayList<NsdServiceInfo> resolveQueue = new ArrayList<NsdServiceInfo>();
    private final ArrayList<DirectHit> directs = new ArrayList<DirectHit>();

    private SystemMirror systemMirror;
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
    private String pendingHost;
    private int pendingPort = Protocol.DEFAULT_PORT;

    private TextView statusTitle;
    private TextView statusDetail;
    private TextView networkLine;
    private TextView warningLine;
    private TextView emptyDevices;
    private TextView qualityHint;
    private LinearLayout deviceList;
    private LinearLayout directList;
    private EditText ipInput;
    private EditText portInput;
    private Button btnNitido;
    private Button btnFluido;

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
        router = (MediaRouter) getSystemService(Context.MEDIA_ROUTER_SERVICE);
        displayManager = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
        nsd = (NsdManager) getSystemService(Context.NSD_SERVICE);

        statusTitle = findViewById(R.id.statusTitle);
        statusDetail = findViewById(R.id.statusDetail);
        networkLine = findViewById(R.id.networkLine);
        warningLine = findViewById(R.id.warningLine);
        emptyDevices = findViewById(R.id.emptyDevices);
        qualityHint = findViewById(R.id.qualityHint);
        deviceList = findViewById(R.id.deviceList);
        directList = findViewById(R.id.directList);
        ipInput = findViewById(R.id.ipInput);
        portInput = findViewById(R.id.portInput);
        btnNitido = findViewById(R.id.btnNitido);
        btnFluido = findViewById(R.id.btnFluido);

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
            @Override public void onClick(View v) { setNitido(true); }
        });
        btnFluido.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { setNitido(false); }
        });
        setNitido(prefs.getBoolean("nitido", true));
        holdWifi();
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (displayManager != null) displayManager.registerDisplayListener(displayListener, handler);
        if (router != null) {
            try {
                router.addCallback(
                        MediaRouter.ROUTE_TYPE_LIVE_VIDEO,
                        routeCallback,
                        MediaRouter.CALLBACK_FLAG_PERFORM_ACTIVE_SCAN);
            } catch (Exception ignored) {
                router.addCallback(MediaRouter.ROUTE_TYPE_LIVE_VIDEO, routeCallback);
            }
        }
        polling = true;
        handler.post(poll);
        if (hasScanPermission()) beginScan();
        refreshDevices();
    }

    @Override
    protected void onStop() {
        polling = false;
        handler.removeCallbacks(poll);
        if (router != null) router.removeCallback(routeCallback);
        if (displayManager != null) displayManager.unregisterDisplayListener(displayListener);
        systemMirror.stopScan();
        stopDiscovery();
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        if (multicast != null && multicast.isHeld()) multicast.release();
        super.onDestroy();
    }

    private void holdWifi() {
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
        systemMirror.startScan();
        startDiscovery();
        refreshDevices();
        refreshStatus();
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
        SystemMirror.Snapshot snap = systemMirror.snapshot();
        int shown = 0;
        for (int i = 0; i < snap.devices.size(); i++) {
            final SystemMirror.WfdDevice device = snap.devices.get(i);
            String detail = device.available ? "Miracast listo" : "Miracast ocupado";
            addRow(deviceList, device.name, detail, "Conectar", new View.OnClickListener() {
                @Override public void onClick(View v) { connectWfd(device); }
            });
            shown++;
        }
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
                String detail = description == null ? "Pantalla del sistema" : description.toString();
                if (route.isConnecting()) detail = "Conectando…";
                addRow(deviceList, name == null ? "Pantalla" : name.toString(), detail, "Conectar", new View.OnClickListener() {
                    @Override public void onClick(View v) { connectRoute(route); }
                });
                shown++;
            }
        }
        emptyDevices.setVisibility(shown == 0 ? View.VISIBLE : View.GONE);

        directList.removeAllViews();
        for (int i = 0; i < directs.size(); i++) {
            final DirectHit hit = directs.get(i);
            addRow(directList, hit.name, hit.host + ":" + hit.port, "Enviar", new View.OnClickListener() {
                @Override public void onClick(View v) { askCapture(hit.host, hit.port); }
            });
        }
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

    private void connectWfd(SystemMirror.WfdDevice device) {
        boolean ok = systemMirror.connect(device.address);
        if (ok) {
            toast("Conectando con " + device.name + "…");
            statusTitle.setText("Conectando");
            statusDetail.setText(device.name);
        } else {
            toast("Android no deja conectar desde la app. Abro la proyección del sistema.");
            openSystemCast();
        }
    }

    private void connectRoute(MediaRouter.RouteInfo route) {
        try {
            router.selectRoute(MediaRouter.ROUTE_TYPE_LIVE_VIDEO, route);
            toast("Conectando…");
        } catch (Exception error) {
            toast("No pude seleccionar esa pantalla. Abro el panel del sistema.");
            openSystemCast();
        }
    }

    private void disconnectMirror() {
        boolean ok = systemMirror.disconnect();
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
        statusTitle.setText("Sin conexión");
        if (snap.featureState == SystemMirror.FEATURE_UNAVAILABLE) {
            statusDetail.setText("Este móvil no anuncia Miracast. En un Pixel es normal. Usa la transmisión directa a un Fire TV con esta app, o el panel del sistema por si el fabricante lo escondió ahí.");
        } else if (snap.blockedReason != null && snap.devices.isEmpty()) {
            statusDetail.setText(snap.blockedReason + " Pulsa «Abrir proyección del sistema»: es el mismo codificador, sin pasar la imagen por la app.");
        } else {
            statusDetail.setText("Pon el televisor en modo recepción y pulsa buscar, o abre la proyección del sistema.");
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
        String host = ipInput.getText().toString().trim();
        int port = Protocol.DEFAULT_PORT;
        try {
            port = Integer.parseInt(portInput.getText().toString().trim());
        } catch (Exception ignored) {
        }
        if (!looksLikeIpv4(host) || port < 1 || port > 65535) {
            toast("Escribe la IP que muestra el televisor, por ejemplo 192.168.1.23");
            return;
        }
        askCapture(host, port);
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
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[] {Manifest.permission.POST_NOTIFICATIONS}, REQ_PERMS);
        }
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
        Intent service = new Intent(this, StreamService.class);
        service.putExtra(StreamService.EXTRA_CODE, resultCode);
        service.putExtra(StreamService.EXTRA_DATA, data);
        service.putExtra(StreamService.EXTRA_HOST, pendingHost);
        service.putExtra(StreamService.EXTRA_PORT, pendingPort);
        service.putExtra(StreamService.EXTRA_NITIDO, nitido());
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(service);
        else startService(service);
        toast("Compartiendo con " + pendingHost);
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
