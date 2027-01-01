package com.espejotv.mirror;

import android.content.Context;
import android.content.pm.PackageManager;
import android.location.LocationManager;
import android.os.Build;

/** Registro corto para copiar y pegar cuando una tele no conecta. */
public final class Diag {
    private static final StringBuilder lines = new StringBuilder();

    private Diag() {}

    public static synchronized void log(String line) {
        lines.append(line).append('\n');
        if (lines.length() > 14000) lines.delete(0, lines.length() - 9000);
    }

    public static synchronized String text() {
        return lines.toString();
    }

    public static String device(Context context) {
        StringBuilder out = new StringBuilder();
        out.append("Espejo TV 1.2.1\n");
        out.append("Móvil: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n');
        out.append("Android: ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
        out.append("Permiso cercanos: ").append(granted(context, "android.permission.NEARBY_WIFI_DEVICES")).append('\n');
        out.append("Permiso ubicación: ").append(granted(context, "android.permission.ACCESS_FINE_LOCATION")).append('\n');
        out.append("Ubicación activa: ").append(locationOn(context)).append('\n');
        out.append("IP Wi-Fi: ").append(String.valueOf(LanFinder.lanIpv4())).append('\n');
        return out.toString();
    }

    private static String granted(Context context, String permission) {
        try {
            return context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED ? "sí" : "no";
        } catch (Exception error) {
            return "no se pudo leer";
        }
    }

    private static String locationOn(Context context) {
        try {
            LocationManager locations = (LocationManager) context.getSystemService(Context.LOCATION_SERVICE);
            if (locations == null) return "desconocida";
            if (Build.VERSION.SDK_INT >= 28) return locations.isLocationEnabled() ? "sí" : "no";
            return "sí";
        } catch (Exception error) {
            return "no se pudo leer";
        }
    }
}
