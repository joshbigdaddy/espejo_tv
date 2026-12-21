package com.espejotv.mirror;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.util.Log;

import java.lang.reflect.InvocationTargetException;
import java.util.ArrayList;

/**
 * Acceso al Miracast del sistema (WifiDisplay). En la mayoría de móviles estas
 * llamadas están reservadas al sistema: si fallan, la app abre el panel de
 * proyección, que usa el mismo codificador de hardware.
 */
public final class SystemMirror {
    private static final String TAG = "EspejoTV";

    public static final int FEATURE_UNAVAILABLE = 0;
    public static final int FEATURE_DISABLED = 1;
    public static final int FEATURE_OFF = 2;
    public static final int FEATURE_ON = 3;

    public static final int DISPLAY_NOT_CONNECTED = 0;
    public static final int DISPLAY_CONNECTING = 1;
    public static final int DISPLAY_CONNECTED = 2;

    public static final class WfdDevice {
        public final String name;
        public final String address;
        public final boolean available;

        public WfdDevice(String name, String address, boolean available) {
            this.name = name;
            this.address = address;
            this.available = available;
        }
    }

    public static final class Snapshot {
        public boolean apiAvailable;
        public String blockedReason;
        public int featureState = -1;
        public int scanState = -1;
        public int activeState = -1;
        public String activeName;
        public String activeAddress;
        public final ArrayList<WfdDevice> devices = new ArrayList<WfdDevice>();
    }

    private final DisplayManager displays;

    public SystemMirror(Context context) {
        displays = (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
    }

    public Snapshot snapshot() {
        Snapshot snap = new Snapshot();
        try {
            Object status = displays.getClass().getMethod("getWifiDisplayStatus").invoke(displays);
            if (status == null) {
                snap.blockedReason = "Este móvil no expone el estado Miracast a las aplicaciones.";
                return snap;
            }
            snap.apiAvailable = true;
            snap.featureState = intMethod(status, "getFeatureState");
            snap.scanState = intMethod(status, "getScanState");
            snap.activeState = intMethod(status, "getActiveDisplayState");
            Object active = status.getClass().getMethod("getActiveDisplay").invoke(status);
            if (active != null) {
                snap.activeName = stringMethod(active, "getDeviceName");
                snap.activeAddress = stringMethod(active, "getDeviceAddress");
            }
            Object list = status.getClass().getMethod("getDisplays").invoke(status);
            if (list instanceof Object[]) {
                Object[] arr = (Object[]) list;
                for (int i = 0; i < arr.length; i++) {
                    Object device = arr[i];
                    if (device == null) continue;
                    String name = stringMethod(device, "getDeviceName");
                    String address = stringMethod(device, "getDeviceAddress");
                    boolean available = true;
                    try {
                        Object value = device.getClass().getMethod("isAvailable").invoke(device);
                        if (value instanceof Boolean) available = (Boolean) value;
                    } catch (Exception ignored) {
                    }
                    if (name == null || name.length() == 0) name = "Pantalla inalámbrica";
                    snap.devices.add(new WfdDevice(name, address == null ? "" : address, available));
                }
            }
        } catch (Throwable error) {
            Throwable cause = unwrap(error);
            snap.apiAvailable = false;
            if (cause instanceof SecurityException) {
                snap.blockedReason = "Android reserva la conexión Miracast al panel del sistema.";
            } else if (cause instanceof NoSuchMethodException) {
                snap.blockedReason = "Este Android no incluye la API de pantalla inalámbrica.";
            } else {
                snap.blockedReason = "No se pudo leer el Miracast del sistema.";
            }
            Log.i(TAG, "wifi display status", cause);
        }
        return snap;
    }

    public boolean startScan() {
        return didInvoke("startWifiDisplayScan");
    }

    public void stopScan() {
        try {
            displays.getClass().getMethod("stopWifiDisplayScan").invoke(displays);
        } catch (Throwable ignored) {
        }
    }

    public boolean connect(String address) {
        if (address == null || address.length() == 0) return false;
        try {
            displays.getClass().getMethod("connectWifiDisplay", String.class).invoke(displays, address);
            return true;
        } catch (Throwable error) {
            Log.i(TAG, "connectWifiDisplay", unwrap(error));
            return false;
        }
    }

    public boolean disconnect() {
        try {
            displays.getClass().getMethod("disconnectWifiDisplay").invoke(displays);
            return true;
        } catch (Throwable error) {
            Log.i(TAG, "disconnectWifiDisplay", unwrap(error));
            return false;
        }
    }

    private boolean didInvoke(String name) {
        try {
            displays.getClass().getMethod(name).invoke(displays);
            return true;
        } catch (Throwable error) {
            Log.i(TAG, name, unwrap(error));
            return false;
        }
    }

    private Object invoke(String name) {
        try {
            return displays.getClass().getMethod(name).invoke(displays);
        } catch (Throwable error) {
            return null;
        }
    }

    private static int intMethod(Object target, String name) throws Exception {
        Object value = target.getClass().getMethod(name).invoke(target);
        return value instanceof Integer ? (Integer) value : -1;
    }

    private static String stringMethod(Object target, String name) throws Exception {
        Object value = target.getClass().getMethod(name).invoke(target);
        return value == null ? null : String.valueOf(value);
    }

    private static Throwable unwrap(Throwable error) {
        if (error instanceof InvocationTargetException && error.getCause() != null) {
            return error.getCause();
        }
        return error;
    }

    public static boolean lowLatencyWifiSupported() {
        return Build.VERSION.SDK_INT >= 29;
    }
}
