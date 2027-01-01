package com.espejotv.mirror;

import android.app.Activity;
import android.graphics.Color;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.DataInputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/** Receptor a pantalla completa. Pensado para Fire TV, Android TV o un segundo móvil. */
public class ReceiverActivity extends Activity implements SurfaceHolder.Callback {
    private static final String TAG = "EspejoTV";

    private final Handler main = new Handler(Looper.getMainLooper());
    private SurfaceView surfaceView;
    private TextView statusView;
    private LinearLayout card;
    private Surface surface;
    private ServerSocket server;
    private NsdManager nsd;
    private NsdManager.RegistrationListener registration;
    private WifiManager.MulticastLock multicast;
    private volatile boolean alive = true;
    private Thread acceptThread;
    private int boundPort = Protocol.DEFAULT_PORT;
    private int videoWidth;
    private int videoHeight;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.parseColor("#10140F"));

        surfaceView = new SurfaceView(this);
        surfaceView.getHolder().addCallback(this);
        root.addView(surfaceView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER));

        card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundColor(Color.parseColor("#E61C2418"));
        card.setPadding(dp(28), dp(28), dp(28), dp(28));
        TextView title = label("Espejo TV", 28, true);
        statusView = label("Preparando…", 18, false);
        statusView.setLineSpacing(dp(4), 1f);
        Button back = new Button(this);
        back.setText("Volver");
        back.setAllCaps(false);
        back.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });
        card.addView(title);
        card.addView(statusView);
        card.addView(back);
        FrameLayout.LayoutParams cardLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM);
        cardLp.leftMargin = dp(20);
        cardLp.rightMargin = dp(20);
        cardLp.bottomMargin = dp(20);
        root.addView(card, cardLp);
        setContentView(root);

        acquireMulticast();
        acceptThread = new Thread(new Runnable() {
            @Override
            public void run() {
                acceptLoop();
            }
        }, "espejo-accept");
        acceptThread.start();
    }

    private TextView label(String text, int sp, boolean bold) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextColor(Color.parseColor("#E8F2E4"));
        view.setTextSize(sp);
        if (bold) view.setTypeface(view.getTypeface(), android.graphics.Typeface.BOLD);
        view.setPadding(0, 0, 0, dp(8));
        return view;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private void acquireMulticast() {
        WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
        if (wifi == null) return;
        multicast = wifi.createMulticastLock("espejotv:recv");
        multicast.setReferenceCounted(false);
        multicast.acquire();
    }

    private void acceptLoop() {
        ServerSocket socket = null;
        int port = Protocol.DEFAULT_PORT;
        for (int attempt = 0; attempt < 8; attempt++) {
            try {
                socket = new ServerSocket();
                socket.setReuseAddress(true);
                socket.bind(new InetSocketAddress(port));
                break;
            } catch (Exception error) {
                port++;
                socket = null;
            }
        }
        if (socket == null) {
            postStatus("No pude abrir el puerto de recepción.");
            return;
        }
        server = socket;
        boundPort = socket.getLocalPort();
        publish(boundPort);
        startBeacon();
        postWaiting();
        while (alive) {
            try {
                socket.setSoTimeout(1000);
                Socket client;
                try {
                    client = socket.accept();
                } catch (java.net.SocketTimeoutException timeout) {
                    continue;
                }
                client.setTcpNoDelay(true);
                client.setReceiveBufferSize(512 * 1024);
                client.setSoTimeout(1500);
                postStatus("Móvil conectado. Esperando imagen…");
                play(client);
            } catch (Exception error) {
                if (alive) Log.w(TAG, "accept", error);
            }
        }
    }

    private void startBeacon() {
        Thread beacon = new Thread(new Runnable() {
            @Override public void run() {
                DatagramSocket socket = null;
                try {
                    socket = new DatagramSocket();
                    socket.setBroadcast(true);
                    byte[] msg = ("ESPEJO1\nEspejo TV\n" + boundPort + "\n").getBytes(StandardCharsets.UTF_8);
                    while (alive) {
                        try {
                            socket.send(new DatagramPacket(msg, msg.length, InetAddress.getByName("255.255.255.255"), LanFinder.BEACON_PORT));
                        } catch (Exception ignored) {
                        }
                        try {
                            Thread.sleep(1000);
                        } catch (InterruptedException ignored) {
                            return;
                        }
                    }
                } catch (Exception error) {
                    Log.w(TAG, "beacon", error);
                } finally {
                    if (socket != null) socket.close();
                }
            }
        }, "espejo-beacon");
        beacon.start();
    }

    private void postWaiting() {
        NetInfo.State net = NetInfo.read(this);
        StringBuilder ips = new StringBuilder();
        if (net.ipv4.isEmpty()) {
            ips.append("sin IP — conéctalo a la Wi-Fi");
        } else {
            for (int i = 0; i < net.ipv4.size(); i++) {
                if (i > 0) ips.append('\n');
                ips.append(net.ipv4.get(i));
            }
        }
        final String text = "Esperando al móvil\n\nEn el teléfono pulsa «Compartir pantalla»\no introduce esta IP y el puerto " + boundPort + ".\n\n" + ips;
        main.post(new Runnable() {
            @Override
            public void run() {
                statusView.setText(text);
                card.setVisibility(View.VISIBLE);
            }
        });
    }

    private void postStatus(final String text) {
        main.post(new Runnable() {
            @Override
            public void run() {
                statusView.setText(text);
                card.setVisibility(View.VISIBLE);
            }
        });
    }

    private void publish(int port) {
        try {
            nsd = (NsdManager) getSystemService(NSD_SERVICE);
        } catch (RuntimeException error) {
            Log.w(TAG, "nsd", error);
            return;
        }
        if (nsd == null) return;
        NsdServiceInfo info = new NsdServiceInfo();
        info.setServiceName("EspejoTV");
        info.setServiceType("_espejotv._tcp.");
        info.setPort(port);
        registration = new NsdManager.RegistrationListener() {
            @Override public void onRegistrationFailed(NsdServiceInfo serviceInfo, int errorCode) {}
            @Override public void onUnregistrationFailed(NsdServiceInfo serviceInfo, int errorCode) {}
            @Override public void onServiceRegistered(NsdServiceInfo serviceInfo) {}
            @Override public void onServiceUnregistered(NsdServiceInfo serviceInfo) {}
        };
        try {
            nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, registration);
        } catch (Exception error) {
            Log.w(TAG, "nsd", error);
        }
    }

    private void play(Socket client) {
        MediaCodec decoder = null;
        try {
            DataInputStream input = new DataInputStream(client.getInputStream());
            Protocol.Header header = Protocol.readHeader(input);
            client.setSoTimeout(20000);
            videoWidth = header.width;
            videoHeight = header.height;
            main.post(new Runnable() {
                @Override
                public void run() {
                    layoutSurface();
                    card.setVisibility(View.GONE);
                }
            });
            long waitSurface = System.currentTimeMillis() + 3000;
            while (surface == null && alive && System.currentTimeMillis() < waitSurface) {
                try {
                    Thread.sleep(20);
                } catch (InterruptedException ignored) {
                    return;
                }
            }
            if (surface == null) {
                postStatus("La pantalla del televisor no está lista.");
                return;
            }
            byte[] csd = null;
            boolean started = false;
            while (alive && !client.isClosed()) {
                Protocol.Frame frame = Protocol.readFrame(input);
                if (frame == null) break;
                if ((frame.flags & Protocol.FLAG_CONFIG) != 0) {
                    csd = frame.data;
                    if (started) continue;
                }
                if (!started) {
                    byte[] extracted = csd != null ? csd : Protocol.extractCsd(frame.data);
                    decoder = startDecoder(extracted, header.width, header.height);
                    started = true;
                    if ((frame.flags & Protocol.FLAG_CONFIG) != 0) continue;
                }
                queue(decoder, frame);
                drain(decoder);
            }
        } catch (Exception error) {
            Log.w(TAG, "play", error);
            if (alive) postWaiting();
        } finally {
            if (decoder != null) {
                try {
                    decoder.stop();
                } catch (Exception ignored) {
                }
                try {
                    decoder.release();
                } catch (Exception ignored) {
                }
            }
            try {
                client.close();
            } catch (Exception ignored) {
            }
            if (alive) postWaiting();
        }
    }

    private MediaCodec startDecoder(byte[] csd, int width, int height) throws Exception {
        MediaCodec decoder = MediaCodec.createDecoderByType("video/avc");
        MediaFormat format = MediaFormat.createVideoFormat("video/avc", width, height);
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, Protocol.MAX_FRAME);
        format.setInteger(MediaFormat.KEY_PRIORITY, 0);
        format.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_FULL);
        if (Build.VERSION.SDK_INT >= 30) {
            format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
        }
        if (csd != null && csd.length > 0) {
            format.setByteBuffer("csd-0", ByteBuffer.wrap(csd));
        }
        try {
            decoder.configure(format, surface, null, 0);
        } catch (Exception first) {
            try {
                decoder.release();
            } catch (Exception ignored) {
            }
            decoder = MediaCodec.createDecoderByType("video/avc");
            MediaFormat plain = MediaFormat.createVideoFormat("video/avc", width, height);
            plain.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, Protocol.MAX_FRAME);
            if (csd != null) plain.setByteBuffer("csd-0", ByteBuffer.wrap(csd));
            decoder.configure(plain, surface, null, 0);
        }
        decoder.start();
        return decoder;
    }

    private void queue(MediaCodec decoder, Protocol.Frame frame) {
        int index = decoder.dequeueInputBuffer(0);
        if (index < 0 && (frame.flags & Protocol.FLAG_KEY) != 0) {
            index = decoder.dequeueInputBuffer(8_000);
        }
        if (index < 0) return;
        ByteBuffer buffer = decoder.getInputBuffer(index);
        if (buffer == null) return;
        buffer.clear();
        if (frame.data.length > buffer.capacity()) return;
        buffer.put(frame.data);
        int flags = 0;
        if ((frame.flags & Protocol.FLAG_KEY) != 0) flags |= MediaCodec.BUFFER_FLAG_KEY_FRAME;
        decoder.queueInputBuffer(index, 0, frame.data.length, Math.max(0, frame.pts), flags);
    }

    private void drain(MediaCodec decoder) {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (true) {
            int index = decoder.dequeueOutputBuffer(info, 0);
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue;
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) return;
            if (index < 0) return;
            decoder.releaseOutputBuffer(index, true);
        }
    }

    private void layoutSurface() {
        if (videoWidth <= 0 || videoHeight <= 0) return;
        int sw = ((View) surfaceView.getParent()).getWidth();
        int sh = ((View) surfaceView.getParent()).getHeight();
        if (sw == 0 || sh == 0) return;
        float videoAspect = videoWidth / (float) videoHeight;
        float screenAspect = sw / (float) sh;
        int w;
        int h;
        if (videoAspect > screenAspect) {
            w = sw;
            h = Math.round(sw / videoAspect);
        } else {
            h = sh;
            w = Math.round(sh * videoAspect);
        }
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(w, h, Gravity.CENTER);
        surfaceView.setLayoutParams(lp);
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        surface = holder.getSurface();
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        surface = holder.getSurface();
        layoutSurface();
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        surface = null;
    }

    @Override
    protected void onDestroy() {
        alive = false;
        if (server != null) {
            try {
                server.close();
            } catch (Exception ignored) {
            }
        }
        if (nsd != null && registration != null) {
            try {
                nsd.unregisterService(registration);
            } catch (Exception ignored) {
            }
        }
        if (multicast != null && multicast.isHeld()) multicast.release();
        super.onDestroy();
    }
}
