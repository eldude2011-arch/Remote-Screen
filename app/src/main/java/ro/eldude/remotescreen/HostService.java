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
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.AudioManager;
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
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.view.Surface;
import android.view.WindowManager;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Iterator;

/**
 * Rulează pe Note 8: trimite ecranul ca video (H.265 sau H.264, codat de cipul video al
 * telefonului) și execută comenzile de la celălalt telefon.
 */
public class HostService extends Service {

    static final String EXTRA_CODE = "code";
    static final String EXTRA_DATA = "data";
    private static final String CHANNEL = "host";

    static volatile boolean running = false;
    static volatile String status = "Oprită";
    /** Setat de ecranul de partajare când o oprești tu (nu se mai repornește singură). */
    static volatile boolean userStopping = false;

    private MediaProjection projection;
    private VirtualDisplay display;
    private HandlerThread captureThread;
    private Handler captureHandler;
    private final Handler main = new Handler(Looper.getMainLooper());

    private int capW, capH, realW, realH;

    // ---- codorul video (o sesiune per conexiune; se refac la rotire)
    private MediaCodec encoder;          // folosit doar pe firul "capture"
    private Surface encoderSurface;
    private String encMime;              // ce codec a cerut / primit telefonul conectat
    private byte encCodecId;
    private int encSession = 0;
    private volatile MediaCodec liveEncoder; // pentru cereri de cadru complet / bitrate din alte fire

    // ---- coada de trimitere (păzită de lock)
    private static final class Packet {
        final byte type; final byte[] data; final boolean frame;
        Packet(byte type, byte[] data, boolean frame) { this.type = type; this.data = data; this.frame = frame; }
    }
    private final Object lock = new Object();
    private final ArrayDeque<Packet> outQ = new ArrayDeque<>();
    private final ArrayDeque<Long> sentAt = new ArrayDeque<>();
    private int inFlight = 0;
    private boolean waitKey = true;
    private byte[] codecConfig;
    private int bitrate, bitrateMin, bitrateMax;
    private long lastRateChange = 0;
    private long rttSum = 0;
    private int rttCount = 0;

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
        if (intent == null) {
            // sistemul a repornit serviciul după ce l-a închis: captura trebuie cerută din nou
            startInForeground();
            HostLog.add(this, "Sistemul a repornit serviciul (fusese închis)");
            AutoStart.requestCapture(this, "serviciu repornit de sistem");
            stopSelf();
            return START_NOT_STICKY;
        }
        if (projection != null) return START_STICKY;
        startInForeground();
        userStopping = false;

        int code = intent.getIntExtra(EXTRA_CODE, Activity.RESULT_CANCELED);
        Intent data = intent.getParcelableExtra(EXTRA_DATA);
        MediaProjectionManager mpm =
                (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        projection = mpm.getMediaProjection(code, data);
        if (projection == null) {
            status = "Permisiunea de captură a fost refuzată";
            HostLog.add(this, status);
            stopSelf();
            return START_NOT_STICKY;
        }
        projection.registerCallback(new MediaProjection.Callback() {
            @Override public void onStop() {
                if (!stopping && !userStopping) HostLog.add(HostService.this, "Captura ecranului a fost oprită de sistem");
                main.post(HostService.this::stopSelf);
            }
        }, main);
        restoreBrightness();   // dacă a rămas întunecat după o oprire bruscă

        captureThread = new HandlerThread("capture");
        captureThread.start();
        captureHandler = new Handler(captureThread.getLooper());
        captureHandler.post(this::setupDisplay);

        acquireBackgroundLocks();
        running = true;
        status = "Aștept celălalt telefon…";
        AutoStart.setWanted(this, true);
        AutoStart.scheduleWatchdog(this);
        HostLog.add(this, "Partajarea a pornit (" + BuildInfo.version(this) + ", video)");
        new Thread(this::serverLoop, "server").start();
        new Thread(this::beaconLoop, "beacon").start();
        return START_STICKY;
    }

    private void startInForeground() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Screen sharing",
                NotificationManager.IMPORTANCE_LOW));
        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, HostActivity.class), PendingIntent.FLAG_IMMUTABLE);
        Notification n = new Notification.Builder(this, CHANNEL)
                .setContentTitle("Remote Screen partajează ecranul")
                .setContentText("Atinge ca s-o oprești")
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

    // ---------------------------------------------------------------- captură + video (firul "capture")

    private void readRealSize() {
        DisplayMetrics dm = new DisplayMetrics();
        ((WindowManager) getSystemService(WINDOW_SERVICE)).getDefaultDisplay().getRealMetrics(dm);
        realW = dm.widthPixels;
        realH = dm.heightPixels;
    }

    /** Mărimea video pentru codorul ales: latura scurtă ~720, multiplu de 16, acceptată de cip. */
    private void computeCaptureSize(String mime) {
        readRealSize();
        int shortReal = Math.min(realW, realH), longReal = Math.max(realW, realH);
        MediaCodecInfo.VideoCapabilities caps = videoCaps(mime);
        for (int sh = Math.min(Proto.CAPTURE_SHORT_SIDE, shortReal); sh >= 240; sh -= 16) {
            int s = sh & ~15;
            int l = Math.round(s * (float) longReal / shortReal) & ~15;
            int w = realW <= realH ? s : l, h = realW <= realH ? l : s;
            if (caps == null || caps.isSizeSupported(w, h)) {
                capW = w;
                capH = h;
                return;
            }
        }
        capW = realW <= realH ? 480 : 848;
        capH = realW <= realH ? 848 : 480;
    }

    private static MediaCodecInfo.VideoCapabilities videoCaps(String mime) {
        try {
            MediaCodec c = MediaCodec.createEncoderByType(mime);
            MediaCodecInfo.VideoCapabilities v = c.getCodecInfo().getCapabilitiesForType(mime).getVideoCapabilities();
            c.release();
            return v;
        } catch (Exception e) {
            return null;
        }
    }

    private int captureDpi() {
        int dpi = getResources().getDisplayMetrics().densityDpi;
        return Math.max(80, dpi * Math.min(capW, capH) / Math.max(1, Math.min(realW, realH)));
    }

    private void setupDisplay() {
        computeCaptureSize(MediaFormat.MIMETYPE_VIDEO_AVC);
        // Fără nimeni conectat ecranul virtual nu are suprafață: nu se codează nimic (economie de baterie).
        display = projection.createVirtualDisplay("RemoteScreen", capW, capH, captureDpi(),
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, null, null, captureHandler);
        captureHandler.postDelayed(this::checkRotation, 1000);
    }

    /** Urmărește rotirea Note 8 (portret / peisaj): refacem codorul pe noua mărime. */
    private void checkRotation() {
        if (stopping || display == null) return;
        if (encoder != null) {
            int oldW = realW, oldH = realH;
            readRealSize();
            if (realW != oldW || realH != oldH) {
                HostLog.add(this, "Ecranul s-a rotit, refac video-ul");
                startEncoder(encMime);
            }
        }
        captureHandler.postDelayed(this::checkRotation, 1000);
    }

    /** Pornește (sau repornește) codorul pentru telefonul conectat. Doar pe firul "capture". */
    private void startEncoder(String wantMime) {
        stopEncoder();
        if (client == null || display == null) return;
        String[] order = MediaFormat.MIMETYPE_VIDEO_HEVC.equals(wantMime)
                ? new String[]{MediaFormat.MIMETYPE_VIDEO_HEVC, MediaFormat.MIMETYPE_VIDEO_AVC}
                : new String[]{MediaFormat.MIMETYPE_VIDEO_AVC};
        for (String mime : order) {
            try {
                computeCaptureSize(mime);
                boolean hevc = MediaFormat.MIMETYPE_VIDEO_HEVC.equals(mime);
                synchronized (lock) {
                    if (encMime == null || !encMime.equals(mime) || bitrate == 0) {
                        bitrate = hevc ? Proto.HEVC_START : Proto.AVC_START;
                    }
                    bitrateMin = hevc ? Proto.HEVC_MIN : Proto.AVC_MIN;
                    bitrateMax = hevc ? Proto.HEVC_MAX : Proto.AVC_MAX;
                    bitrate = Math.max(bitrateMin, Math.min(bitrateMax, bitrate));
                }
                MediaFormat f = MediaFormat.createVideoFormat(mime, capW, capH);
                f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
                f.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
                f.setInteger(MediaFormat.KEY_FRAME_RATE, Proto.FPS);
                f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 10);   // cadre complete cerem noi la nevoie
                f.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L); // ecran static: tot trimite
                f.setInteger(MediaFormat.KEY_PRIORITY, 0);             // timp real
                MediaCodec c = MediaCodec.createEncoderByType(mime);
                try {
                    MediaCodecInfo.EncoderCapabilities ec = c.getCodecInfo().getCapabilitiesForType(mime).getEncoderCapabilities();
                    if (ec.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)) {
                        f.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);
                    }
                } catch (Exception ignored) {}
                c.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                Surface surf = c.createInputSurface();
                c.start();

                encoder = c;
                encoderSurface = surf;
                encMime = mime;
                encCodecId = hevc ? Proto.CODEC_HEVC : Proto.CODEC_AVC;
                liveEncoder = c;
                int session = ++encSession;

                ByteBuffer fmt = ByteBuffer.allocate(9);
                fmt.putInt(capW).putInt(capH).put(encCodecId);
                synchronized (lock) {
                    codecConfig = null;
                    waitKey = true;
                    clearFrames();
                    outQ.addLast(new Packet(Proto.T_FORMAT, fmt.array(), false));
                    lock.notifyAll();
                }
                display.resize(capW, capH, captureDpi());
                display.setSurface(surf);
                new Thread(() -> drainLoop(c, session), "encoder").start();
                status = "Conectat: " + clientAddr() + " · " + (hevc ? "H.265" : "H.264") + " " + capW + "×" + capH;
                HostLog.add(this, "Video " + (hevc ? "H.265" : "H.264") + " " + capW + "×" + capH
                        + ", " + (bitrate / 1000) + " kb/s");
                return;
            } catch (Exception e) {
                HostLog.add(this, "Codorul " + mime + " nu a pornit: " + e.getMessage());
                stopEncoder();
            }
        }
        HostLog.add(this, "Niciun codor video nu a pornit");
    }

    private void stopEncoder() {
        encSession++;
        liveEncoder = null;
        if (display != null) try { display.setSurface(null); } catch (Exception ignored) {}
        if (encoder != null) {
            try { encoder.stop(); } catch (Exception ignored) {}
            try { encoder.release(); } catch (Exception ignored) {}
        }
        if (encoderSurface != null) encoderSurface.release();
        encoder = null;
        encoderSurface = null;
    }

    /** Scoate cadrele codate din cip și le pune în coada de trimitere. */
    private void drainLoop(MediaCodec c, int session) {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (!stopping && session == encSession) {
            int idx;
            try {
                idx = c.dequeueOutputBuffer(info, 50_000);
            } catch (Exception e) {
                break;   // codorul a fost oprit
            }
            if (idx < 0) continue;
            byte[] data;
            try {
                ByteBuffer b = c.getOutputBuffer(idx);
                data = new byte[info.size];
                if (b != null && info.size > 0) {
                    b.position(info.offset);
                    b.limit(info.offset + info.size);
                    b.get(data);
                }
                c.releaseOutputBuffer(idx, false);
            } catch (Exception e) {
                break;
            }
            if (info.size == 0) continue;
            if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                synchronized (lock) {
                    codecConfig = data;
                    outQ.addLast(new Packet(Proto.T_CONFIG, data, false));
                    lock.notifyAll();
                }
            } else {
                onEncodedFrame(data, (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0);
            }
        }
    }

    private void onEncodedFrame(byte[] data, boolean key) {
        boolean askKey = false;
        synchronized (lock) {
            if (client == null) return;
            if (waitKey && !key) return;
            int queuedFrames = 0;
            for (Packet p : outQ) if (p.frame) queuedFrames++;
            if (inFlight + queuedFrames >= Proto.MAX_IN_FLIGHT) {
                // rețeaua nu ține pasul: aruncăm ce s-a adunat și o luăm de la un cadru complet
                clearFrames();
                waitKey = true;
                askKey = true;
                lowerBitrate(0.6f);
            } else {
                if (key) waitKey = false;
                byte[] pkt = new byte[data.length + 1];
                pkt[0] = (byte) (key ? 1 : 0);
                System.arraycopy(data, 0, pkt, 1, data.length);
                outQ.addLast(new Packet(Proto.T_FRAME, pkt, true));
                lock.notifyAll();
            }
        }
        if (askKey) requestKeyFrame();
    }

    private void clearFrames() {
        Iterator<Packet> it = outQ.iterator();
        while (it.hasNext()) if (it.next().frame) it.remove();
    }

    private void requestKeyFrame() {
        MediaCodec c = liveEncoder;
        if (c == null) return;
        try {
            Bundle b = new Bundle();
            b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
            c.setParameters(b);
        } catch (Exception ignored) {}
    }

    /** Apelat sub lock. */
    private void lowerBitrate(float factor) {
        int nb = Math.max(bitrateMin, (int) (bitrate * factor));
        if (nb != bitrate) { bitrate = nb; applyBitrate(); }
        lastRateChange = SystemClock.uptimeMillis();
    }

    private void applyBitrate() {
        MediaCodec c = liveEncoder;
        if (c == null) return;
        try {
            Bundle b = new Bundle();
            b.putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bitrate);
            c.setParameters(b);
        } catch (Exception ignored) {}
    }

    /** Confirmarea unui cadru: eliberează locul și ajustează calitatea după cât a durat drumul. */
    private void onAck() {
        synchronized (lock) {
            if (inFlight > 0) inFlight--;
            Long t = sentAt.pollFirst();
            long now = SystemClock.uptimeMillis();
            if (t != null) { rttSum += now - t; rttCount++; }
            if (now - lastRateChange > 1500 && rttCount >= 10) {
                long avg = rttSum / rttCount;
                if (avg > 300) {
                    lowerBitrate(0.75f);
                } else if (avg < 120 && bitrate < bitrateMax) {
                    bitrate = Math.min(bitrateMax, (int) (bitrate * 1.15f));
                    applyBitrate();
                    lastRateChange = now;
                }
                rttSum = 0;
                rttCount = 0;
            }
            lock.notifyAll();
        }
    }

    // ---------------------------------------------------------------- rețea

    private String clientAddr() {
        Socket s = client;
        return s == null ? "?" : s.getInetAddress().getHostAddress();
    }

    private void serverLoop() {
        try {
            server = new ServerSocket();
            server.setReuseAddress(true);
            server.bind(new java.net.InetSocketAddress(Proto.TCP_PORT));
            while (!stopping) {
                Socket s = server.accept();
                Socket old = client;
                if (old != null) try { old.close(); } catch (Exception ignored) {}
                s.setTcpNoDelay(true);
                s.setSoTimeout(Proto.TIMEOUT_MS);
                try { s.setSendBufferSize(256 * 1024); } catch (Exception ignored) {}
                synchronized (lock) {
                    inFlight = 0;
                    sentAt.clear();
                    outQ.clear();
                    rttSum = 0;
                    rttCount = 0;
                    client = s;
                }
                status = "Conectat: " + s.getInetAddress().getHostAddress();
                HostLog.add(this, "S-a conectat " + s.getInetAddress().getHostAddress());
                wakeScreen();
                new Thread(() -> sendLoop(s), "send").start();
                new Thread(() -> readLoop(s), "read").start();
                // codorul pornește când telefonul spune ce știe să decodeze ("H ...")
            }
        } catch (Exception e) {
            if (!stopping) {
                status = "Eroare de rețea: " + e.getMessage();
                HostLog.add(this, status);
            }
        }
    }

    private void sendLoop(Socket s) {
        try {
            DataOutputStream out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream(), 64 * 1024));
            long lastSend = SystemClock.uptimeMillis();
            while (!stopping && client == s) {
                Packet p = null;
                synchronized (lock) {
                    while (!stopping && client == s) {
                        Packet head = outQ.peekFirst();
                        if (head != null && (!head.frame || inFlight < Proto.MAX_IN_FLIGHT)) {
                            p = outQ.pollFirst();
                            if (p.frame) {
                                inFlight++;
                                sentAt.addLast(SystemClock.uptimeMillis());
                            }
                            break;
                        }
                        long idle = SystemClock.uptimeMillis() - lastSend;
                        if (idle >= Proto.PING_MS) break;          // semnal de viață
                        lock.wait(Proto.PING_MS - idle);
                    }
                }
                if (stopping || client != s) break;
                if (p == null) {
                    out.writeInt(0);
                } else {
                    out.writeInt(p.data.length + 1);
                    out.writeByte(p.type);
                    out.write(p.data);
                }
                // trimitem imediat dacă nu mai e nimic în coadă
                boolean more;
                synchronized (lock) { more = !outQ.isEmpty(); }
                if (!more) out.flush();
                lastSend = SystemClock.uptimeMillis();
            }
        } catch (Exception ignored) {
        }
        dropClient(s, "trimitere");
    }

    private void readLoop(Socket s) {
        String why = "citire";
        try {
            DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
            while (!stopping && client == s) {
                String cmd = in.readUTF();
                if (cmd.equals("A")) onAck();
                else if (cmd.equals("P")) { /* semnal de viață */ }
                else if (cmd.equals("R")) {
                    synchronized (lock) { waitKey = true; clearFrames(); }
                    requestKeyFrame();
                } else if (cmd.startsWith("H")) {
                    String want = cmd.contains("hevc") ? MediaFormat.MIMETYPE_VIDEO_HEVC : MediaFormat.MIMETYPE_VIDEO_AVC;
                    captureHandler.post(() -> { if (client == s) startEncoder(want); });
                } else main.post(() -> handle(cmd));
            }
        } catch (java.net.SocketTimeoutException e) {
            why = "fără semn de la telefon " + (Proto.TIMEOUT_MS / 1000) + " s";
        } catch (Exception ignored) {
        }
        dropClient(s, why);
    }

    private void dropClient(Socket s, String why) {
        try { s.close(); } catch (Exception ignored) {}
        boolean was = false;
        synchronized (lock) {
            if (client == s) {
                client = null;
                was = true;
                outQ.clear();
                status = "Aștept celălalt telefon…";
                releaseScreen();
            }
            lock.notifyAll();
        }
        if (was) {
            if (captureHandler != null) captureHandler.post(() -> { if (client == null) stopEncoder(); });
            if (!stopping) HostLog.add(this, "S-a deconectat (" + why + ")");
            main.post(() -> {
                ControlService cs = ControlService.get();
                if (cs != null) cs.touchCancel();
                restoreBrightness();
            });
        }
    }

    private float[] xy(String s) {
        String[] p = s.split(",");
        return new float[]{Float.parseFloat(p[0]), Float.parseFloat(p[1])};
    }

    private void handle(String cmd) {
        try {
            ControlService cs = ControlService.get();
            if (cmd.startsWith("D ") || cmd.startsWith("M ") || cmd.startsWith("U ")) {
                if (cs == null) return;
                float[] p = xy(cmd.substring(2));
                switch (cmd.charAt(0)) {
                    case 'D': cs.touchDown(p[0], p[1]); break;
                    case 'M': cs.touchMove(p[0], p[1]); break;
                    default: cs.touchUp(p[0], p[1]); break;
                }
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
                    case "DIM 1":
                        dimScreen();
                        break;
                    case "DIM 0":
                        restoreBrightness();
                        break;
                    default:
                        if (cs != null) cs.key(k);
                }
            }
        } catch (Exception ignored) {
        }
    }

    // ---------------------------------------------------------------- ecran întunecat (🌙)

    /** Luminozitate minimă (pe AMOLED aproape negru); oglindirea și atingerile merg normal. */
    private void dimScreen() {
        if (!Settings.System.canWrite(this)) {
            HostLog.add(this, "🌙 nu merge: lipsește permisiunea „Modificare setări sistem”");
            return;
        }
        android.content.SharedPreferences p = getSharedPreferences("host", MODE_PRIVATE);
        try {
            if (!p.getBoolean("dimmed", false)) {
                p.edit()
                        .putInt("saved_brightness", Settings.System.getInt(getContentResolver(), Settings.System.SCREEN_BRIGHTNESS, 128))
                        .putInt("saved_mode", Settings.System.getInt(getContentResolver(), Settings.System.SCREEN_BRIGHTNESS_MODE, 0))
                        .putBoolean("dimmed", true)
                        .apply();
            }
            Settings.System.putInt(getContentResolver(), Settings.System.SCREEN_BRIGHTNESS_MODE,
                    Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL);
            Settings.System.putInt(getContentResolver(), Settings.System.SCREEN_BRIGHTNESS, 0);
        } catch (Exception e) {
            HostLog.add(this, "🌙 eroare: " + e.getMessage());
        }
    }

    private void restoreBrightness() {
        android.content.SharedPreferences p = getSharedPreferences("host", MODE_PRIVATE);
        if (!p.getBoolean("dimmed", false) || !Settings.System.canWrite(this)) return;
        try {
            Settings.System.putInt(getContentResolver(), Settings.System.SCREEN_BRIGHTNESS, p.getInt("saved_brightness", 128));
            Settings.System.putInt(getContentResolver(), Settings.System.SCREEN_BRIGHTNESS_MODE, p.getInt("saved_mode", 0));
        } catch (Exception ignored) {
        }
        p.edit().putBoolean("dimmed", false).apply();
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

    // ---------------------------------------------------------------- energie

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
        // Android 10+: latență mică; Note 8 (Android 9): înaltă performanță
        int mode = Build.VERSION.SDK_INT >= 29 ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
        wifiLock = wm.createWifiLock(mode, "RemoteScreen:wifi");
        wifiLock.acquire();
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level >= TRIM_MEMORY_RUNNING_LOW) HostLog.add(this, "Memorie puțină pe telefon (nivel " + level + ")");
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        super.onTaskRemoved(rootIntent);
        HostLog.add(this, "Aplicația a fost scoasă din lista celor recente");
    }

    @Override
    public void onDestroy() {
        boolean byUser = userStopping;
        stopping = true;
        running = false;
        status = "Oprită";
        restoreBrightness();
        if (byUser) {
            HostLog.add(this, "Partajarea a fost oprită de tine");
        } else if (projection != null || AutoStart.wanted(this)) {
            HostLog.add(this, "Partajarea s-a oprit fără să o oprești tu; repornesc în 5 s");
            AutoStart.scheduleRestart(this, 5000);
        }
        try { if (server != null) server.close(); } catch (Exception ignored) {}
        Socket c = client;
        if (c != null) try { c.close(); } catch (Exception ignored) {}
        synchronized (lock) { lock.notifyAll(); }
        if (captureHandler != null) {
            captureHandler.post(() -> {
                stopEncoder();
                if (display != null) display.release();
                display = null;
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
