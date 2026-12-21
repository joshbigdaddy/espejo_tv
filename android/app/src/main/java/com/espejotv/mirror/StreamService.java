package com.espejotv.mirror;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Surface;
import android.view.WindowManager;

import java.io.DataOutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;

/**
 * Captura la pantalla y la envía en H.264 de hardware, sin cola de frames.
 * El modo nítido sube bitrate y perfil, no el búfer: la latencia no cambia.
 */
public class StreamService extends Service {
    public static final String EXTRA_CODE = "code";
    public static final String EXTRA_DATA = "data";
    public static final String EXTRA_HOST = "host";
    public static final String EXTRA_PORT = "port";
    public static final String EXTRA_NITIDO = "nitido";
    public static final String ACTION_STOP = "com.espejotv.mirror.STOP";

    public static volatile boolean running = false;
    public static volatile String statusText = "";

    private static final String TAG = "EspejoTV";
    private static final String CHANNEL = "espejo_stream";
    private static final int NOTIF_ID = 7;

    private HandlerThread thread;
    private Handler worker;
    private MediaProjection projection;
    private VirtualDisplay virtualDisplay;
    private MediaCodec encoder;
    private Socket socket;
    private DataOutputStream output;
    private Surface inputSurface;
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;
    private volatile boolean pumping;
    private volatile boolean releasing;

    public static Intent stopIntent(Context context) {
        Intent intent = new Intent(context, StreamService.class);
        intent.setAction(ACTION_STOP);
        return intent;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || ACTION_STOP.equals(intent.getAction())) {
            shutdown();
            return START_NOT_STICKY;
        }
        if (running) {
            return START_NOT_STICKY;
        }
        final int resultCode = intent.getIntExtra(EXTRA_CODE, 0);
        final Intent data = readData(intent);
        final String host = intent.getStringExtra(EXTRA_HOST);
        final int port = intent.getIntExtra(EXTRA_PORT, Protocol.DEFAULT_PORT);
        final boolean nitido = intent.getBooleanExtra(EXTRA_NITIDO, true);
        if (data == null || host == null || host.length() == 0) {
            statusText = "Faltan datos para conectar.";
            stopSelf();
            return START_NOT_STICKY;
        }
        startAsForeground("Conectando con " + host);
        try {
            MediaProjectionManager manager =
                    (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
            projection = manager.getMediaProjection(resultCode, data);
        } catch (Exception error) {
            Log.e(TAG, "projection", error);
            running = false;
            statusText = "El sistema no autorizó la captura de pantalla.";
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (projection == null) {
            running = false;
            statusText = "El sistema no autorizó la captura de pantalla.";
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }
        projection.registerCallback(new MediaProjection.Callback() {
            @Override
            public void onStop() {
                if (!releasing) shutdown();
            }
        }, new Handler(android.os.Looper.getMainLooper()));
        running = true;
        statusText = "Conectando con " + host + "…";
        thread = new HandlerThread("espejo-encoder");
        thread.start();
        worker = new Handler(thread.getLooper());
        worker.post(new Runnable() {
            @Override
            public void run() {
                pump(resultCode, data, host, port, nitido);
            }
        });
        return START_NOT_STICKY;
    }

    private Intent readData(Intent intent) {
        if (Build.VERSION.SDK_INT >= 33) {
            return intent.getParcelableExtra(EXTRA_DATA, Intent.class);
        }
        return intent.getParcelableExtra(EXTRA_DATA);
    }

    private void pump(int resultCode, Intent data, String host, int port, boolean nitido) {
        pumping = true;
        releasing = false;
        try {
            holdRadios();
            if (projection == null) {
                fail("El sistema no autorizó la captura de pantalla.");
                return;
            }

            socket = new Socket();
            socket.setTcpNoDelay(true);
            socket.setSendBufferSize(512 * 1024);
            socket.connect(new InetSocketAddress(host, port), 5000);
            output = new DataOutputStream(socket.getOutputStream());

            Size size = chooseSize(nitido);
            int bitrate = chooseBitrate(size.width, size.height, nitido);
            encoder = openEncoder(size.width, size.height, bitrate, nitido);
            inputSurface = encoder.createInputSurface();
            encoder.start();
            BundleSync.request(encoder);

            virtualDisplay = projection.createVirtualDisplay(
                    "EspejoTV",
                    size.width,
                    size.height,
                    size.dpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    inputSurface,
                    null,
                    worker);

            Protocol.writeHeader(output, size.width, size.height, 30, bitrate);
            String mode = nitido ? "nítido" : "compatible";
            statusText = "En vivo · " + size.width + "×" + size.height + " · " + (bitrate / 1_000_000) + " Mb/s · " + mode;
            updateNotification("Compartiendo pantalla (" + mode + ")");

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            while (pumping) {
                int index = encoder.dequeueOutputBuffer(info, 20_000);
                if (index == MediaCodec.INFO_TRY_AGAIN_LATER) continue;
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue;
                if (index < 0) continue;
                ByteBuffer buffer = encoder.getOutputBuffer(index);
                if (buffer != null && info.size > 0) {
                    byte[] bytes = new byte[info.size];
                    buffer.position(info.offset);
                    buffer.limit(info.offset + info.size);
                    buffer.get(bytes);
                    int frameFlags = 0;
                    if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                        frameFlags |= Protocol.FLAG_CONFIG;
                    }
                    if ((info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                            || (info.flags & MediaCodec.BUFFER_FLAG_SYNC_FRAME) != 0) {
                        frameFlags |= Protocol.FLAG_KEY;
                    }
                    Protocol.writeFrame(output, bytes, frameFlags, info.presentationTimeUs);
                }
                encoder.releaseOutputBuffer(index, false);
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
            }
        } catch (Exception error) {
            Log.e(TAG, "stream", error);
            if (pumping) fail(human(error));
        } finally {
            releaseMedia();
            if (running) {
                running = false;
                stopForeground(STOP_FOREGROUND_REMOVE);
                stopSelf();
            }
        }
    }

    private void fail(String message) {
        statusText = message;
        pumping = false;
    }

    private static String human(Exception error) {
        String message = error.getMessage();
        if (message == null) return "Se cortó la transmisión.";
        String lower = message.toLowerCase();
        if (lower.contains("econnrefused") || lower.contains("failed to connect") || lower.contains("connection refused")) {
            return "El televisor no acepta la conexión. Ábrelo en modo televisor y comprueba la IP.";
        }
        if (lower.contains("timed out") || lower.contains("timeout")) {
            return "Tiempo de espera agotado. El móvil y el televisor tienen que estar en la misma Wi-Fi, sin VPN.";
        }
        if (lower.contains("network is unreachable") || lower.contains("no route")) {
            return "No hay ruta hasta esa IP. Revisa que sea la IP que muestra el televisor.";
        }
        return "Se cortó la transmisión.";
    }

    private void holdRadios() {
        PowerManager power = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (power != null) {
            wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "espejotv:stream");
            wakeLock.setReferenceCounted(false);
            wakeLock.acquire(2L * 60L * 60L * 1000L);
        }
        WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (wifi != null) {
            int mode = Build.VERSION.SDK_INT >= 29
                    ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                    : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
            wifiLock = wifi.createWifiLock(mode, "espejotv:stream");
            wifiLock.setReferenceCounted(false);
            wifiLock.acquire();
        }
    }

    private Size chooseSize(boolean nitido) {
        DisplayMetrics metrics = new DisplayMetrics();
        WindowManager wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
        if (Build.VERSION.SDK_INT >= 30 && wm != null) {
            android.graphics.Rect bounds = wm.getCurrentWindowMetrics().getBounds();
            metrics.widthPixels = bounds.width();
            metrics.heightPixels = bounds.height();
            metrics.densityDpi = getResources().getDisplayMetrics().densityDpi;
        } else if (wm != null) {
            wm.getDefaultDisplay().getRealMetrics(metrics);
        } else {
            metrics.widthPixels = 1080;
            metrics.heightPixels = 1920;
            metrics.densityDpi = 440;
        }
        int longSide = nitido ? 1920 : 1280;
        int srcW = Math.max(2, metrics.widthPixels);
        int srcH = Math.max(2, metrics.heightPixels);
        float scale = Math.min(1f, longSide / (float) Math.max(srcW, srcH));
        int width = align16(Math.round(srcW * scale));
        int height = align16(Math.round(srcH * scale));
        int dpi = Math.max(120, Math.round(metrics.densityDpi * scale));
        return new Size(width, height, dpi);
    }

    private static int chooseBitrate(int width, int height, boolean nitido) {
        double pixels = width * (double) height;
        double base = 1920d * 1080d;
        double target = (nitido ? 14_000_000d : 8_000_000d) * (pixels / base);
        int bitrate = (int) target;
        int min = nitido ? 8_000_000 : 4_000_000;
        int max = nitido ? 16_000_000 : 8_000_000;
        if (bitrate < min) bitrate = min;
        if (bitrate > max) bitrate = max;
        return bitrate;
    }

    private MediaCodec openEncoder(int width, int height, int bitrate, boolean nitido) throws Exception {
        Exception last = null;
        boolean[] profiles = nitido ? new boolean[] {true, false} : new boolean[] {false};
        for (int i = 0; i < profiles.length; i++) {
            MediaCodec codec = MediaCodec.createEncoderByType("video/avc");
            MediaFormat format = baseFormat(width, height, bitrate, profiles[i]);
            try {
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                return codec;
            } catch (Exception error) {
                last = error;
                try {
                    codec.release();
                } catch (Exception ignored) {
                }
            }
        }
        MediaCodec codec = MediaCodec.createEncoderByType("video/avc");
        MediaFormat plain = MediaFormat.createVideoFormat("video/avc", width, height);
        plain.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        plain.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
        plain.setInteger(MediaFormat.KEY_FRAME_RATE, 30);
        plain.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
        try {
            codec.configure(plain, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            return codec;
        } catch (Exception error) {
            try {
                codec.release();
            } catch (Exception ignored) {
            }
            if (last != null) throw last;
            throw error;
        }
    }

    private static MediaFormat baseFormat(int width, int height, int bitrate, boolean high) {
        MediaFormat format = MediaFormat.createVideoFormat("video/avc", width, height);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        format.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
        format.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, 30);
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
        format.setInteger(MediaFormat.KEY_PRIORITY, 0);
        format.setInteger(MediaFormat.KEY_LATENCY, 0);
        format.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_FULL);
        format.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709);
        format.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO);
        if (Build.VERSION.SDK_INT >= 29) {
            format.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
            format.setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1);
        }
        if (Build.VERSION.SDK_INT >= 30) {
            format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
        }
        if (high) {
            format.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh);
            format.setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel42);
        }
        return format;
    }

    private static int align16(int value) {
        int aligned = value & ~15;
        return aligned < 16 ? 16 : aligned;
    }

    private void startAsForeground(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26 && nm != null) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL, "Duplicación de pantalla", NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("Avisos mientras se comparte la pantalla");
            nm.createNotificationChannel(channel);
        }
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent content = PendingIntent.getActivity(
                this, 1, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(
                this, 2, stopIntent(this), PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL)
                : new Notification.Builder(this);
        builder.setSmallIcon(R.drawable.ic_stat_cast)
                .setContentTitle("Espejo TV")
                .setContentText(text)
                .setContentIntent(content)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(
                        R.drawable.ic_stat_cast, "Detener", stop).build());
        Notification notification = builder.build();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } else {
            startForeground(NOTIF_ID, notification);
        }
    }

    private void updateNotification(String text) {
        startAsForeground(text);
    }

    private void shutdown() {
        pumping = false;
        running = false;
        statusText = "Transmisión detenida.";
        if (worker != null) {
            worker.post(new Runnable() {
                @Override
                public void run() {
                    releaseMedia();
                    stopForeground(STOP_FOREGROUND_REMOVE);
                    stopSelf();
                }
            });
        } else {
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
        }
    }

    private void releaseMedia() {
        if (releasing) return;
        releasing = true;
        pumping = false;
        if (virtualDisplay != null) {
            try {
                virtualDisplay.release();
            } catch (Exception ignored) {
            }
            virtualDisplay = null;
        }
        if (encoder != null) {
            try {
                encoder.stop();
            } catch (Exception ignored) {
            }
            try {
                encoder.release();
            } catch (Exception ignored) {
            }
            encoder = null;
        }
        if (inputSurface != null) {
            inputSurface.release();
            inputSurface = null;
        }
        if (projection != null) {
            try {
                projection.stop();
            } catch (Exception ignored) {
            }
            projection = null;
        }
        if (output != null) {
            try {
                output.close();
            } catch (Exception ignored) {
            }
            output = null;
        }
        if (socket != null) {
            try {
                socket.close();
            } catch (Exception ignored) {
            }
            socket = null;
        }
        if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        wifiLock = null;
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        wakeLock = null;
        if (thread != null) {
            thread.quitSafely();
            thread = null;
            worker = null;
        }
    }

    @Override
    public void onDestroy() {
        pumping = false;
        running = false;
        super.onDestroy();
    }

    private static final class Size {
        final int width;
        final int height;
        final int dpi;

        Size(int width, int height, int dpi) {
            this.width = width;
            this.height = height;
            this.dpi = dpi;
        }
    }

    /** Pide un fotograma clave ya, para que el televisor pinte sin esperar al GOP. */
    private static final class BundleSync {
        static void request(MediaCodec codec) {
            try {
                android.os.Bundle bundle = new android.os.Bundle();
                bundle.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
                codec.setParameters(bundle);
            } catch (Exception ignored) {
            }
        }
    }
}
