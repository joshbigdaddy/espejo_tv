package com.espejotv.mirror;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.media.Image;
import android.media.ImageReader;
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
import java.io.IOException;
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
    public static final String EXTRA_MODE = "mode";
    public static final String EXTRA_CONTROL = "control";
    public static final String EXTRA_LONG = "longSide";
    public static final String EXTRA_BITRATE = "bitrate";
    public static final String EXTRA_FPS = "fps";
    public static final String EXTRA_GOP = "gop";
    public static final String EXTRA_PROFILE = "profile";
    public static final String EXTRA_LOWLAT = "lowlat";
    public static final String EXTRA_RANGE = "range";
    public static final String MODE_TCP = "tcp";
    public static final String MODE_DLNA = "dlna";
    public static final String MODE_SMART = "smart";
    public static final String MODE_CAST = "cast";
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
    private HlsLive hls;
    private CastChannel castChannel;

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
        if (running && pumping) {
            Diag.log("Ya había una transmisión, no empiezo otra");
            statusText = "Ya hay una transmisión. Pulsa «Detener transmisión directa» y vuelve a conectar.";
            return START_NOT_STICKY;
        }
        final int resultCode = intent.getIntExtra(EXTRA_CODE, 0);
        final Intent data = readData(intent);
        final String host = intent.getStringExtra(EXTRA_HOST);
        final int port = intent.getIntExtra(EXTRA_PORT, Protocol.DEFAULT_PORT);
        final boolean nitido = intent.getBooleanExtra(EXTRA_NITIDO, true);
        final String mode = intent.getStringExtra(EXTRA_MODE);
        final String control = intent.getStringExtra(EXTRA_CONTROL);
        final int longSide = intent.getIntExtra(EXTRA_LONG, nitido ? 1920 : 1280);
        final int bitratePref = intent.getIntExtra(EXTRA_BITRATE, nitido ? 14_000_000 : 8_000_000);
        final int fps = intent.getIntExtra(EXTRA_FPS, 30);
        final int gop = intent.getIntExtra(EXTRA_GOP, 1);
        final int profile = intent.getIntExtra(EXTRA_PROFILE, nitido ? 2 : 0);
        final boolean lowLat = intent.getBooleanExtra(EXTRA_LOWLAT, true);
        final boolean fullRange = intent.getBooleanExtra(EXTRA_RANGE, true);
        Diag.log("Envío " + mode + " hacia " + host + ":" + port);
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
                pump(host, port, nitido, mode == null ? MODE_TCP : mode, control, longSide, bitratePref, fps, gop, profile, lowLat, fullRange);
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

    private void pump(String host, int port, boolean nitido, String mode, String control,
                      int longSide, int bitratePref, int fps, int gop, int profile, boolean lowLat, boolean fullRange) {
        pumping = true;
        releasing = false;
        LiveHttp live = null;
        HlsLive castHls = null;
        try {
            holdRadios();
            if (projection == null) {
                fail("El sistema no autorizó la captura de pantalla.");
                return;
            }
            boolean dlna = MODE_DLNA.equals(mode);
            boolean cast = MODE_CAST.equals(mode);
            if (MODE_SMART.equals(mode)) {
                pumpSmart(host);
                return;
            }
            if (dlna) {
                profile = MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline;
                fullRange = false;
                fps = 30;
                if (longSide > 1280) longSide = 1280;
            }
            if (!dlna && !cast) {
                connectTcp(host, port);
            } else if (dlna) {
                live = new LiveHttp();
                live.start();
                statusText = "Preparando un vídeo que la Samsung pueda abrir…";
            } else {
                castHls = new HlsLive();
                hls = castHls;
                castHls.start();
                statusText = "Preparando la imagen para Cast…";
            }

            Size size = chooseSize(longSide);
            int bitrate = bitratePref > 0 ? bitratePref : chooseBitrate(size.width, size.height, nitido);
            int frames = fps == 60 ? 60 : 30;
            encoder = openEncoder(size.width, size.height, bitrate, profile, frames, gop, lowLat, fullRange);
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

            if (!dlna && !cast) Protocol.writeHeader(output, size.width, size.height, frames, bitrate);
            String label = size.width + "×" + size.height + " · " + (bitrate / 1_000_000) + " Mb/s · " + frames + " fps";
            statusText = (cast ? "Preparando Cast · " : dlna ? "Preparando Samsung · " : "En vivo · ") + label;
            updateNotification("Compartiendo pantalla");
            boolean castAsked = false;
            boolean dlnaAsked = false;
            int videoFrames = 0;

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
                    if (dlna) {
                        if ((frameFlags & Protocol.FLAG_CONFIG) == 0) {
                            live.write(bytes, info.presentationTimeUs, (frameFlags & Protocol.FLAG_KEY) != 0);
                            videoFrames++;
                        }
                        if (!dlnaAsked && live.hasPicture()) {
                            dlnaAsked = true;
                            final String picture = label;
                            final LiveHttp server = live;
                            new Thread(new Runnable() {
                                @Override public void run() { openDlna(control, picture, server); }
                            }, "espejo-dlna").start();
                        }
                    } else if (cast) {
                        if ((frameFlags & Protocol.FLAG_CONFIG) == 0) {
                            castHls.write(bytes, info.presentationTimeUs, (frameFlags & Protocol.FLAG_KEY) != 0);
                        }
                        if (!castAsked && (castHls.segmentsReady() >= 1 || videoFrames >= 20)) {
                            castAsked = true;
                            Diag.log("Cast: hay imagen, pido a la tele que abra");
                            final String urlHost = host;
                            final int urlPort = port;
                            final String picture = label;
                            new Thread(new Runnable() {
                                @Override public void run() { openCast(urlHost, urlPort, picture); }
                            }, "espejo-cast-open").start();
                        }
                    } else {
                        Protocol.writeFrame(output, bytes, frameFlags, info.presentationTimeUs);
                    }
                }
                encoder.releaseOutputBuffer(index, false);
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
            }
        } catch (Exception error) {
            Log.e(TAG, "stream", error);
            Diag.log("Transmisión parada: " + error.getClass().getSimpleName() + " " + error.getMessage());
            if (pumping) fail(human(error, host, port));
        } finally {
            if (live != null) live.close();
            if (castHls != null) castHls.close();
            if (castChannel != null) castChannel.close();
            releaseMedia();
            if (running) {
                running = false;
                stopForeground(STOP_FOREGROUND_REMOVE);
                stopSelf();
            }
        }
    }

    private void pumpSmart(String host) {
        JpegLive live = new JpegLive();
        ImageReader reader = null;
        HandlerThread images = new HandlerThread("espejo-jpeg");
        try {
            int port = live.start();
            String ip = LanFinder.lanIpv4();
            if (ip == null) throw new IOException("no hay IP en la Wi-Fi");
            final String page = "http://" + ip + ":" + port + "/";
            Diag.log("Smart View página " + page);
            int[] size = smartSize();
            reader = ImageReader.newInstance(size[0], size[1], PixelFormat.RGBA_8888, 2);
            images.start();
            final ImageReader source = reader;
            final JpegLive sink = live;
            reader.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
                private long last;
                @Override public void onImageAvailable(ImageReader ignored) {
                    Image image = null;
                    try {
                        image = source.acquireLatestImage();
                        if (image == null) return;
                        long now = android.os.SystemClock.elapsedRealtime();
                        if (now - last < 90) return;
                        last = now;
                        byte[] jpeg = jpegOf(image);
                        if (jpeg != null) sink.frame(jpeg);
                    } catch (Exception error) {
                        Diag.log("Smart View imagen: " + error.getMessage());
                    } finally {
                        if (image != null) image.close();
                    }
                }
            }, new Handler(images.getLooper()));
            virtualDisplay = projection.createVirtualDisplay(
                    "EspejoTV-Smart", size[0], size[1], size[2],
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    reader.getSurface(), null, null);
            statusText = "Abriendo Smart View…";
            updateNotification("Smart View");
            String result = SmartView.open(this, host, page);
            statusText = result;
            updateNotification("Smart View");
            Diag.log(result);
            if (JpegLive.requests == 0) {
                pumping = false;
                fail(result);
                return;
            }
            while (pumping) {
                Thread.sleep(400);
            }
        } catch (Exception error) {
            Diag.log("Smart View paró: " + error.getMessage());
            if (pumping) fail(error.getMessage() == null ? "Smart View no abrió" : error.getMessage());
            pumping = false;
        } finally {
            live.close();
            images.quit();
            if (reader != null) reader.close();
        }
    }

    private int[] smartSize() {
        DisplayMetrics metrics = new DisplayMetrics();
        WindowManager window = (WindowManager) getSystemService(WINDOW_SERVICE);
        if (window != null) window.getDefaultDisplay().getRealMetrics(metrics);
        int width = Math.max(metrics.widthPixels, 720);
        int height = Math.max(metrics.heightPixels, 1280);
        float scale = 1280f / Math.max(width, height);
        if (scale > 1f) scale = 1f;
        int w = Math.max(2, ((int) (width * scale)) / 2 * 2);
        int h = Math.max(2, ((int) (height * scale)) / 2 * 2);
        int dpi = metrics.densityDpi > 0 ? metrics.densityDpi : 320;
        return new int[] {w, h, dpi};
    }

    private static byte[] jpegOf(Image image) {
        Image.Plane plane = image.getPlanes()[0];
        ByteBuffer buffer = plane.getBuffer();
        int pixelStride = plane.getPixelStride();
        int rowStride = plane.getRowStride();
        int width = image.getWidth();
        int height = image.getHeight();
        int rowPixels = rowStride / Math.max(pixelStride, 1);
        Bitmap full = Bitmap.createBitmap(rowPixels, height, Bitmap.Config.ARGB_8888);
        buffer.rewind();
        full.copyPixelsFromBuffer(buffer);
        Bitmap frame = full;
        if (rowPixels != width) frame = Bitmap.createBitmap(full, 0, 0, width, height);
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        frame.compress(Bitmap.CompressFormat.JPEG, 70, out);
        if (frame != full) frame.recycle();
        full.recycle();
        return out.toByteArray();
    }

    private void openDlna(String control, String picture, LiveHttp server) {
        try {
            String ip = LanFinder.lanIpv4();
            if (ip == null) throw new IOException("no hay IP en la Wi-Fi");
            if (server == null) throw new IOException("no hay imagen que enviar");
            if (control == null) throw new IOException("el televisor no publicó control DLNA");
            String url = "http://" + ip + ":" + server.port() + "/live.ts";
            statusText = "Pidiendo a la tele que reproduzca…";
            Diag.log("DLNA TS " + url);
            Dlna.play(control, url);
            statusText = "En la tele · " + picture;
            updateNotification("Compartiendo pantalla");
        } catch (Exception error) {
            Log.e(TAG, "dlna", error);
            Diag.log("DLNA error: " + error.getMessage());
            if (pumping) fail(error.getMessage() == null ? "La tele rechazó el vídeo" : error.getMessage());
            pumping = false;
        }
    }

    private void openCast(String host, int port, String picture) {
        try {
            String ip = LanFinder.lanIpv4();
            if (ip == null) throw new IOException("no hay IP en la Wi-Fi");
            if (hls == null) throw new IOException("no hay imagen que enviar");
            statusText = "Abriendo Cast en " + host + "…";
            Diag.log("Cast: conectando con " + host + ":" + port);
            CastChannel channel = new CastChannel();
            castChannel = channel;
            channel.open(host, port, "http://" + ip + ":" + hls.port() + "/live.m3u8");
            Diag.log("Cast: la tele aceptó el vídeo");
            statusText = "En la tele por Cast · " + picture;
            updateNotification("Compartiendo pantalla");
        } catch (Exception error) {
            Log.e(TAG, "cast", error);
            String message = error.getMessage() == null ? "" : error.getMessage();
            Diag.log("Cast paró: " + error.getClass().getSimpleName() + " " + message);
            boolean closed = message.contains("timed out") || message.contains("timeout")
                    || message.toLowerCase().contains("refused") || message.contains("EHOSTUNREACH");
            if (pumping) {
                fail(closed
                        ? "Este Fire TV no tiene Google Cast. Activa el modo espejo y conéctalo en la lista Miracast."
                        : message);
            }
            pumping = false;
        }
    }

    private void connectTcp(String host, int port) throws IOException, InterruptedException {
        IOException last = null;
        for (int attempt = 1; attempt <= 4; attempt++) {
            try {
                Socket next = LanRoute.open(this, host, port, 5000);
                try {
                    next.setSendBufferSize(512 * 1024);
                } catch (Exception ignored) {
                }
                socket = next;
                output = new DataOutputStream(socket.getOutputStream());
                return;
            } catch (IOException error) {
                last = error;
                String why = error.getMessage() == null ? "" : " · " + error.getMessage();
                statusText = "Reintento " + attempt + "/4 con " + host + ":" + port + why;
                if (attempt < 4) Thread.sleep(600);
            }
        }
        if (last != null) throw last;
        throw new IOException("no se pudo conectar con " + host + ":" + port);
    }

    private void fail(String message) {
        statusText = message;
        pumping = false;
    }

    private static String human(Exception error, String host, int port) {
        String message = error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
        String lower = message.toLowerCase();
        String where = host + ":" + port;
        if (lower.contains("econnrefused") || lower.contains("connection refused") || lower.contains("failed to connect") || lower.contains("refused")) {
            return "Nada acepta conexiones en " + where + ". En el televisor abre Espejo TV y pulsa «Usar este aparato como televisor». Copia la IP y el puerto que muestra.";
        }
        if (lower.contains("timed out") || lower.contains("timeout")) {
            return "Sin respuesta de " + where + ". Misma Wi-Fi, VPN apagada y el receptor abierto en esa IP.";
        }
        if (lower.contains("network is unreachable") || lower.contains("no route") || lower.contains("enetunreach")) {
            return "No hay ruta hasta " + where + ". Esa IP no está en la Wi-Fi de este móvil.";
        }
        if (lower.contains("rechazó") || lower.contains("dlna") || lower.contains("reproducción")) {
            return message;
        }
        return "No pude conectar con " + where + ". " + message;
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

    private Size chooseSize(int longSide) {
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
        int cap = longSide >= 2500 ? 2560 : longSide >= 1600 ? 1920 : 1280;
        int srcW = Math.max(2, metrics.widthPixels);
        int srcH = Math.max(2, metrics.heightPixels);
        float scale = Math.min(1f, cap / (float) Math.max(srcW, srcH));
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

    private MediaCodec openEncoder(int width, int height, int bitrate, int profile, int fps, int gop,
                                   boolean lowLat, boolean fullRange) throws Exception {
        Exception last = null;
        int interval = gop < 0 ? 1 : gop;
        int[] profiles = profile >= 2
                ? new int[] {MediaCodecInfo.CodecProfileLevel.AVCProfileHigh, MediaCodecInfo.CodecProfileLevel.AVCProfileMain, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline}
                : profile == 1
                ? new int[] {MediaCodecInfo.CodecProfileLevel.AVCProfileMain, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline}
                : new int[] {MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline};
        for (int i = 0; i < profiles.length; i++) {
            MediaCodec codec = MediaCodec.createEncoderByType("video/avc");
            MediaFormat format = baseFormat(width, height, bitrate, profiles[i], fps, interval, lowLat, fullRange);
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
        plain.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        plain.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, interval);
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

    private static MediaFormat baseFormat(int width, int height, int bitrate, int profile, int fps, int gop,
                                          boolean lowLat, boolean fullRange) {
        MediaFormat format = MediaFormat.createVideoFormat("video/avc", width, height);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        format.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
        format.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, gop);
        format.setInteger(MediaFormat.KEY_PRIORITY, 0);
        format.setInteger(MediaFormat.KEY_LATENCY, lowLat ? 0 : 1);
        if (fullRange) format.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_FULL);
        format.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709);
        format.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO);
        if (Build.VERSION.SDK_INT >= 29) {
            format.setInteger(MediaFormat.KEY_MAX_B_FRAMES, lowLat ? 0 : 1);
            format.setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1);
            format.setInteger(MediaFormat.KEY_OPERATING_RATE, fps);
        }
        if (Build.VERSION.SDK_INT >= 30 && lowLat) {
            format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
        }
        format.setInteger(MediaFormat.KEY_PROFILE, profile);
        format.setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel42);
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
