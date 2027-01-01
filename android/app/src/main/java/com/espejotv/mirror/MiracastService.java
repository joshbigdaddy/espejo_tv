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
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Surface;
import android.view.WindowManager;

import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;

/** Emisor Miracast: RTSP Wi-Fi Display y vídeo H.264 en MPEG-TS/RTP. */
public class MiracastService extends Service {
    public static final String EXTRA_CODE = "code";
    public static final String EXTRA_DATA = "data";
    public static final String EXTRA_SINK = "sink";
    public static final String EXTRA_PORT = "port";
    public static final String EXTRA_LOCAL = "local";
    public static final String EXTRA_NITIDO = "nitido";
    public static final String ACTION_STOP = "com.espejotv.mirror.MIRROR_STOP";

    public static volatile boolean running;
    public static volatile String statusText = "";
    private static volatile boolean failed;

    public static boolean failed() {
        return failed;
    }

    public static void clearFailed() {
        failed = false;
    }

    private static final String TAG = "EspejoTV";
    private static final String CHANNEL = "espejo_miracast";

    private HandlerThread thread;
    private MediaProjection projection;
    private VirtualDisplay virtualDisplay;
    private MediaCodec encoder;
    private Surface inputSurface;
    private Socket rtsp;
    private DatagramSocket udp;
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;
    private int useSide = 1920;
    private int useRate = 14_000_000;
    private int useFps = 30;
    private int useGop = 1;
    private int useProfile = 2;
    private boolean useLow = true;
    private boolean useRange = true;
    private volatile boolean pumping;
    private volatile boolean releasing;

    public static Intent stopIntent(Context context) {
        Intent intent = new Intent(context, MiracastService.class);
        intent.setAction(ACTION_STOP);
        return intent;
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || ACTION_STOP.equals(intent.getAction())) {
            shutdown();
            return START_NOT_STICKY;
        }
        final int resultCode = intent.getIntExtra(EXTRA_CODE, 0);
        final Intent data = Build.VERSION.SDK_INT >= 33
                ? intent.getParcelableExtra(EXTRA_DATA, Intent.class)
                : intent.getParcelableExtra(EXTRA_DATA);
        final String sink = intent.getStringExtra(EXTRA_SINK);
        final int port = intent.getIntExtra(EXTRA_PORT, 7236);
        final String local = intent.getStringExtra(EXTRA_LOCAL);
        Diag.log("Servicio Miracast " + sink + ":" + port + " local " + local);
        final boolean nitido = intent.getBooleanExtra(EXTRA_NITIDO, true);
        useSide = intent.getIntExtra("longSide", nitido ? 1920 : 1280);
        useRate = intent.getIntExtra("bitrate", nitido ? 14_000_000 : 8_000_000);
        useFps = intent.getIntExtra("fps", 30);
        useGop = intent.getIntExtra("gop", 1);
        useProfile = intent.getIntExtra("profile", nitido ? 2 : 0);
        useLow = intent.getBooleanExtra("lowlat", true);
        useRange = intent.getBooleanExtra("range", true);
        startForegroundNote("Negociando Miracast…");
        try {
            MediaProjectionManager manager = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
            projection = manager.getMediaProjection(resultCode, data);
        } catch (Exception error) {
            fail("El sistema no autorizó la captura.");
            return START_NOT_STICKY;
        }
        if (projection == null || sink == null || local == null) {
            fail("Faltan datos del enlace Miracast.");
            return START_NOT_STICKY;
        }
        running = true;
        statusText = "Negociando Miracast con " + sink + "…";
        thread = new HandlerThread("espejo-wfd");
        thread.start();
        new Handler(thread.getLooper()).post(new Runnable() {
            @Override public void run() { pump(sink, port, local, nitido); }
        });
        return START_NOT_STICKY;
    }

    private void pump(String sink, int port, String local, boolean nitido) {
        pumping = true;
        releasing = false;
        try {
            hold();
            WfdRtsp.Deal deal = new WfdRtsp().open(sink, port, local);
            rtsp = deal.socket;
            InetAddress localAddr = literal(local);
            InetAddress sinkAddr = literal(sink);
            udp = new DatagramSocket(null);
            udp.setReuseAddress(true);
            if (MiracastFinder.activeNetwork != null) {
                try {
                    MiracastFinder.activeNetwork.bindSocket(udp);
                } catch (Exception ignored) {
                }
            }
            udp.bind(new InetSocketAddress(localAddr, 0));
            udp.setTrafficClass(0x10);
            TsRtp rtp = new TsRtp(udp, sinkAddr, deal.rtpPort);
            int[] size = captureSize();
            encoder = encoder(size[0], size[1], size[2]);
            inputSurface = encoder.createInputSurface();
            encoder.start();
            Bundle sync = new Bundle();
            sync.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
            encoder.setParameters(sync);
            virtualDisplay = projection.createVirtualDisplay(
                    "EspejoTV-Miracast", size[0], size[1], size[3],
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    inputSurface, null, null);
            statusText = "Miracast en vivo · " + size[0] + "×" + size[1];
            startForegroundNote(statusText);
            final Socket session = rtsp;
            Thread keepalive = new Thread(new Runnable() {
                @Override public void run() {
                    WfdRtsp rtspClient = new WfdRtsp();
                    while (pumping) {
                        try {
                            rtspClient.keepAlive(session);
                        } catch (java.net.SocketTimeoutException ignored) {
                        } catch (Exception error) {
                            pumping = false;
                        }
                    }
                }
            }, "espejo-rtsp");
            keepalive.start();
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            while (pumping) {
                if (WfdRtsp.wantKeyFrame) {
                    WfdRtsp.wantKeyFrame = false;
                    Bundle again = new Bundle();
                    again.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
                    try {
                        encoder.setParameters(again);
                    } catch (Exception ignored) {
                    }
                }
                int index = encoder.dequeueOutputBuffer(info, 15000);
                if (index == MediaCodec.INFO_TRY_AGAIN_LATER) continue;
                if (index < 0) continue;
                ByteBuffer buffer = encoder.getOutputBuffer(index);
                if (buffer != null && info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                    byte[] bytes = new byte[info.size];
                    buffer.position(info.offset);
                    buffer.limit(info.offset + info.size);
                    buffer.get(bytes);
                    boolean key = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                            || (info.flags & MediaCodec.BUFFER_FLAG_SYNC_FRAME) != 0;
                    rtp.send(bytes, info.presentationTimeUs, key);
                }
                encoder.releaseOutputBuffer(index, false);
            }
        } catch (Exception error) {
            Log.e(TAG, "miracast", error);
            failed = true;
            Diag.log("Miracast paró: " + error.getClass().getSimpleName() + " " + error.getMessage());
            if (pumping) statusText = human(error);
        } finally {
            releaseAll();
            running = false;
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
        }
    }

    private static InetAddress literal(String host) throws java.net.UnknownHostException {
        if (host != null) {
            String[] parts = host.split("\\.");
            if (parts.length == 4) {
                try {
                    byte[] raw = new byte[] {
                            (byte) Integer.parseInt(parts[0]),
                            (byte) Integer.parseInt(parts[1]),
                            (byte) Integer.parseInt(parts[2]),
                            (byte) Integer.parseInt(parts[3])
                    };
                    return InetAddress.getByAddress(raw);
                } catch (Exception ignored) {
                }
            }
        }
        return InetAddress.getByName(host);
    }

    private MediaCodec encoder(int width, int height, int bitrate) throws Exception {
        int profile = useProfile >= 2
                ? MediaCodecInfo.CodecProfileLevel.AVCProfileHigh
                : useProfile == 1
                ? MediaCodecInfo.CodecProfileLevel.AVCProfileMain
                : MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline;
        MediaCodec codec = MediaCodec.createEncoderByType("video/avc");
        MediaFormat format = MediaFormat.createVideoFormat("video/avc", width, height);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        format.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
        format.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, useFps == 60 ? 60 : 30);
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, Math.max(0, useGop));
        format.setInteger(MediaFormat.KEY_PRIORITY, 0);
        format.setInteger(MediaFormat.KEY_LATENCY, useLow ? 0 : 1);
        if (useRange) format.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_FULL);
        if (Build.VERSION.SDK_INT >= 29) {
            format.setInteger(MediaFormat.KEY_MAX_B_FRAMES, useLow ? 0 : 1);
            format.setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1);
        }
        if (Build.VERSION.SDK_INT >= 30 && useLow) format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
        format.setInteger(MediaFormat.KEY_PROFILE, profile);
        format.setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel42);
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            return codec;
        } catch (Exception first) {
            try {
                codec.release();
            } catch (Exception ignored) {
            }
            codec = MediaCodec.createEncoderByType("video/avc");
            MediaFormat plain = MediaFormat.createVideoFormat("video/avc", width, height);
            plain.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            plain.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
            plain.setInteger(MediaFormat.KEY_FRAME_RATE, useFps == 60 ? 60 : 30);
            plain.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, Math.max(1, useGop));
            codec.configure(plain, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            return codec;
        }
    }

    private int[] captureSize() {
        DisplayMetrics metrics = new DisplayMetrics();
        WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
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
            metrics.densityDpi = 420;
        }
        int cap = useSide >= 2500 ? 2560 : useSide >= 1600 ? 1920 : 1280;
        float scale = Math.min(1f, cap / (float) Math.max(metrics.widthPixels, metrics.heightPixels));
        int w = Math.max(16, ((int) (metrics.widthPixels * scale)) & ~15);
        int h = Math.max(16, ((int) (metrics.heightPixels * scale)) & ~15);
        int rate = useRate > 0 ? useRate : 14_000_000;
        int dpi = Math.max(120, Math.round(metrics.densityDpi * scale));
        return new int[] {w, h, rate, dpi};
    }

    private void hold() {
        PowerManager power = (PowerManager) getSystemService(POWER_SERVICE);
        if (power != null) {
            wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "espejotv:wfd");
            wakeLock.setReferenceCounted(false);
            wakeLock.acquire(2L * 60L * 60L * 1000L);
        }
        WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
        if (wifi != null) {
            int mode = Build.VERSION.SDK_INT >= 29
                    ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                    : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
            wifiLock = wifi.createWifiLock(mode, "espejotv:wfd");
            wifiLock.setReferenceCounted(false);
            wifiLock.acquire();
        }
    }

    private void fail(String message) {
        failed = true;
        Diag.log("Miracast: " + message);
        statusText = message;
        running = false;
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    private static String human(Exception error) {
        String message = error.getMessage() == null ? "" : error.getMessage().toLowerCase();
        if (message.contains("refused") || message.contains("timed out") || message.contains("timeout") || message.contains("no respondió")) {
            return "La tele no completó Miracast. Déjala en Screen Mirroring y acepta la conexión si lo pide.";
        }
        return "Se cortó la sesión Miracast.";
    }

    private void shutdown() {
        pumping = false;
        running = false;
        statusText = "Miracast detenido.";
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    private void releaseAll() {
        if (releasing) return;
        releasing = true;
        pumping = false;
        if (virtualDisplay != null) {
            try { virtualDisplay.release(); } catch (Exception ignored) {}
            virtualDisplay = null;
        }
        if (encoder != null) {
            try { encoder.stop(); } catch (Exception ignored) {}
            try { encoder.release(); } catch (Exception ignored) {}
            encoder = null;
        }
        if (inputSurface != null) {
            inputSurface.release();
            inputSurface = null;
        }
        if (projection != null) {
            try { projection.stop(); } catch (Exception ignored) {}
            projection = null;
        }
        if (udp != null) {
            udp.close();
            udp = null;
        }
        if (rtsp != null) {
            try { rtsp.close(); } catch (Exception ignored) {}
            rtsp = null;
        }
        if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        if (thread != null) {
            thread.quitSafely();
            thread = null;
        }
    }

    private void startForegroundNote(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26 && nm != null) {
            NotificationChannel channel = new NotificationChannel(CHANNEL, "Miracast", NotificationManager.IMPORTANCE_LOW);
            nm.createNotificationChannel(channel);
        }
        PendingIntent stop = PendingIntent.getService(
                this, 3, stopIntent(this), PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
        builder.setSmallIcon(R.drawable.ic_stat_cast)
                .setContentTitle("Espejo TV")
                .setContentText(text)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(R.drawable.ic_stat_cast, "Detener", stop).build());
        Notification notification = builder.build();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(8, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } else {
            startForeground(8, notification);
        }
    }

    @Override
    public void onDestroy() {
        pumping = false;
        running = false;
        super.onDestroy();
    }
}
