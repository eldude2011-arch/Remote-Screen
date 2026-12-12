package ro.eldude.remotescreen;

import android.app.Activity;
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
import android.hardware.display.VirtualDisplay;
import android.media.AudioManager;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.view.WindowManager;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/** Runs on the shared phone: mirrors the screen and executes remote commands. */
public class HostService extends Service {

    static final String EXTRA_CODE = "code";
    static final String EXTRA_DATA = "data";
    private static final String CHANNEL = "host";

    static volatile boolean running = false;
    static volatile String status = "Stopped";

    private MediaProjection projection;
    private VirtualDisplay display;
    private ImageReader reader;
    private HandlerThread captureThread;
    private Handler captureHandler;
    private final Handler main = new Handler(Looper.getMainLooper());

    private int capW, capH, realW, realH;

    // Latest captured frame, guarded by frameLock.
    private final Object frameLock = new Object();
    private Bitmap latest;
    private long latestSeq = 0;

    private ByteBuffer copyBuf;
    private Bitmap padded;
    private long lastGrab = 0;
    private boolean grabPending = false;

    private volatile boolean stopping = false;
    private volatile Socket client;
    private ServerSocket server;
    private PowerManager.WakeLock cpuLock;
    private PowerManager.WakeLock screenLock;
    private WifiManager.WifiLock wifiLock;

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || projection != null) return START_NOT_STICKY;
        startInForeground();

        int code = intent.getIntExtra(EXTRA_CODE, Activity.RESULT_CANCELED);
        Intent data = intent.getParcelableExtra(EXTRA_DATA);
        MediaProjectionManager mpm =
                (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        projection = mpm.getMediaProjection(code, data);
        if (projection == null) {
            status = "Screen capture permission was refused";
            stopSelf();
            return START_NOT_STICKY;
        }
        projection.registerCallback(new MediaProjection.Callback() {
            @Override public void onStop() { main.post(HostService.this::stopSelf); }
        }, main);

        captureThread = new HandlerThread("capture");
        captureThread.start();
        captureHandler = new Handler(captureThread.getLooper());
        captureHandler.post(this::setupCapture);

        acquireBackgroundLocks();
        running = true;
        status = "Waiting for the other phone…";
        new Thread(this::serverLoop, "server").start();
        new Thread(this::beaconLoop, "beacon").start();
        return START_NOT_STICKY;
    }

    private void startInForeground() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Screen sharing",
                NotificationManager.IMPORTANCE_LOW));
        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, HostActivity.class), PendingIntent.FLAG_IMMUTABLE);
        Notification n = new Notification.Builder(this, CHANNEL)
                .setContentTitle("Remote Screen is sharing this screen")
                .setContentText("Open to stop")
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .setContentIntent(open)
                .setOngoing(true)
                .build();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } else {
            startForeground(1, n);
        }
    }

    // ---------------------------------------------------------------- capture

    private void readRealSize() {
        DisplayMetrics dm = new DisplayMetrics();
        ((WindowManager) getSystemService(WINDOW_SERVICE)).getDefaultDisplay().getRealMetrics(dm);
        realW = dm.widthPixels;
        realH = dm.heightPixels;
        int shortSide = Math.min(Proto.CAPTURE_WIDTH, Math.min(realW, realH));
        if (realW <= realH) {
            capW = shortSide;
            capH = Math.round(shortSide * (float) realH / realW) & ~1;
        } else {
            capH = shortSide;
            capW = Math.round(shortSide * (float) realW / realH) & ~1;
        }
    }

    private int captureDpi() {
        int dpi = getResources().getDisplayMetrics().densityDpi;
        return Math.max(80, dpi * Math.min(capW, capH) / Math.max(1, Math.min(realW, realH)));
    }

    private void setupCapture() {
        readRealSize();
        reader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 2);
        reader.setOnImageAvailableListener(r -> onFrame(), captureHandler);
        display = projection.createVirtualDisplay("RemoteScreen", capW, capH, captureDpi(),
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.getSurface(), null, captureHandler);
        captureHandler.postDelayed(this::checkRotation, 1000);
    }

    /** Follow the phone turning between portrait and landscape. */
    private void checkRotation() {
        if (stopping || display == null) return;
        int oldW = capW, oldH = capH;
        readRealSize();
        if (capW != oldW || capH != oldH) {
            ImageReader old = reader;
            reader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 2);
            reader.setOnImageAvailableListener(r -> onFrame(), captureHandler);
            display.resize(capW, capH, captureDpi());
            display.setSurface(reader.getSurface());
            old.close();
            padded = null;
            copyBuf = null;
        }
        captureHandler.postDelayed(this::checkRotation, 1000);
    }

    private void onFrame() {
        if (client == null) {
            // Nobody watching: just drop frames cheaply.
            Image img = reader.acquireLatestImage();
            if (img != null) img.close();
            return;
        }
        long wait = Proto.MIN_FRAME_INTERVAL_MS - (SystemClock.uptimeMillis() - lastGrab);
        if (wait > 0) {
            if (!grabPending) {
                grabPending = true;
                captureHandler.postDelayed(this::grab, wait);
            }
            return;
        }
        grab();
    }

    private void grab() {
        grabPending = false;
        if (reader == null) return;
        Image img;
        try {
            img = reader.acquireLatestImage();
        } catch (Exception e) {
            return;
        }
        if (img == null) return;
        lastGrab = SystemClock.uptimeMillis();
        try {
            int w = img.getWidth(), h = img.getHeight();
            Image.Plane plane = img.getPlanes()[0];
            int pixelStride = plane.getPixelStride();
            int rowStride = plane.getRowStride();
            int paddedW = rowStride / pixelStride;
            int need = rowStride * h;
            if (copyBuf == null || copyBuf.capacity() != need) copyBuf = ByteBuffer.allocateDirect(need);
            copyBuf.clear();
            ByteBuffer src = plane.getBuffer();
            src.rewind();
            copyBuf.put(src);
            copyBuf.rewind();
            if (padded == null || padded.getWidth() != paddedW || padded.getHeight() != h) {
                padded = Bitmap.createBitmap(paddedW, h, Bitmap.Config.ARGB_8888);
            }
            padded.copyPixelsFromBuffer(copyBuf);
            Bitmap frame = Bitmap.createBitmap(padded, 0, 0, w, h);
            synchronized (frameLock) {
                latest = frame;
                latestSeq++;
                frameLock.notifyAll();
            }
        } catch (Exception ignored) {
        } finally {
            img.close();
        }
    }

    // ---------------------------------------------------------------- network

    private void serverLoop() {
        try {
            server = new ServerSocket(Proto.TCP_PORT);
            server.setReuseAddress(true);
            while (!stopping) {
                Socket s = server.accept();
                Socket old = client;
                if (old != null) try { old.close(); } catch (Exception ignored) {}
                s.setTcpNoDelay(true);
                client = s;
                status = "Connected: " + s.getInetAddress().getHostAddress();
                wakeScreen();
                new Thread(() -> sendLoop(s), "send").start();
                new Thread(() -> readLoop(s), "read").start();
                // Ask for a fresh frame right away.
                captureHandler.post(this::grab);
            }
        } catch (Exception e) {
            if (!stopping) status = "Network error: " + e.getMessage();
        }
    }

    private void sendLoop(Socket s) {
        long sent = -1;
        ByteArrayOutputStream jpeg = new ByteArrayOutputStream(64 * 1024);
        try {
            DataOutputStream out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream(), 64 * 1024));
            while (!stopping && client == s) {
                Bitmap frame;
                synchronized (frameLock) {
                    while ((latest == null || latestSeq == sent) && !stopping && client == s) {
                        frameLock.wait(1000);
                    }
                    if (stopping || client != s) break;
                    frame = latest;
                    sent = latestSeq;
                }
                jpeg.reset();
                frame.compress(Bitmap.CompressFormat.JPEG, Proto.JPEG_QUALITY, jpeg);
                out.writeInt(jpeg.size());
                jpeg.writeTo(out);
                out.flush();
            }
        } catch (Exception ignored) {
        }
        dropClient(s);
    }

    private void readLoop(Socket s) {
        try {
            DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
            while (!stopping && client == s) {
                String cmd = in.readUTF();
                main.post(() -> handle(cmd));
            }
        } catch (Exception ignored) {
        }
        dropClient(s);
    }

    private void dropClient(Socket s) {
        try { s.close(); } catch (Exception ignored) {}
        synchronized (frameLock) {
            if (client == s) {
                client = null;
                status = "Waiting for the other phone…";
                releaseScreen();
            }
            frameLock.notifyAll();
        }
    }

    private void handle(String cmd) {
        try {
            if (cmd.startsWith("G ")) {
                int sp = cmd.indexOf(' ', 2);
                long dur = Long.parseLong(cmd.substring(2, sp));
                String[] pts = cmd.substring(sp + 1).split(";");
                float[] p = new float[pts.length * 2];
                for (int i = 0; i < pts.length; i++) {
                    String[] xy = pts[i].split(",");
                    p[i * 2] = Float.parseFloat(xy[0]);
                    p[i * 2 + 1] = Float.parseFloat(xy[1]);
                }
                ControlService cs = ControlService.get();
                if (cs != null) cs.gesture(p, dur);
            } else if (cmd.startsWith("K ")) {
                String k = cmd.substring(2);
                AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
                switch (k) {
                    case "VOLUP":
                        am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, 0);
                        break;
                    case "VOLDOWN":
                        am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, 0);
                        break;
                    case "WAKE":
                        wakeScreen();
                        break;
                    default:
                        ControlService cs = ControlService.get();
                        if (cs != null) cs.key(k);
                }
            }
        } catch (Exception ignored) {
        }
    }

    private void beaconLoop() {
        byte[] msg = (Proto.BEACON + Build.MANUFACTURER + " " + Build.MODEL)
                .getBytes(StandardCharsets.UTF_8);
        try (DatagramSocket ds = new DatagramSocket()) {
            ds.setBroadcast(true);
            InetAddress bcast = InetAddress.getByName("255.255.255.255");
            while (!stopping) {
                try {
                    ds.send(new DatagramPacket(msg, msg.length, bcast, Proto.UDP_PORT));
                } catch (Exception ignored) {}
                Thread.sleep(2000);
            }
        } catch (Exception ignored) {
        }
    }

    // ---------------------------------------------------------------- power

    @SuppressWarnings("deprecation")
    private void wakeScreen() {
        main.post(() -> {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (screenLock != null && screenLock.isHeld()) screenLock.release();
            // Dim (not bright) to save the screen; ACQUIRE_CAUSES_WAKEUP turns it on.
            screenLock = pm.newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK
                    | PowerManager.ACQUIRE_CAUSES_WAKEUP, "RemoteScreen:screen");
            screenLock.acquire(6 * 60 * 60 * 1000L);
        });
    }

    private void releaseScreen() {
        main.post(() -> {
            if (screenLock != null && screenLock.isHeld()) screenLock.release();
            screenLock = null;
        });
    }

    @SuppressWarnings("deprecation")
    private void acquireBackgroundLocks() {
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        cpuLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "RemoteScreen:cpu");
        cpuLock.acquire();
        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
        wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "RemoteScreen:wifi");
        wifiLock.acquire();
    }

    @Override
    public void onDestroy() {
        stopping = true;
        running = false;
        status = "Stopped";
        try { if (server != null) server.close(); } catch (Exception ignored) {}
        Socket c = client;
        if (c != null) try { c.close(); } catch (Exception ignored) {}
        synchronized (frameLock) { frameLock.notifyAll(); }
        if (captureHandler != null) {
            captureHandler.post(() -> {
                if (display != null) display.release();
                if (reader != null) reader.close();
                display = null;
                reader = null;
                captureThread.quitSafely();
            });
        }
        if (projection != null) projection.stop();
        projection = null;
        if (screenLock != null && screenLock.isHeld()) screenLock.release();
        if (cpuLock != null && cpuLock.isHeld()) cpuLock.release();
        if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        super.onDestroy();
    }
}
