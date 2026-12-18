package ro.eldude.remotescreen;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.SharedPreferences;
import android.media.MediaCodec;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.graphics.Color;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputType;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Rulează pe telefonul tău: afișează video-ul de pe Note 8 și trimite atingerile. */
public class ClientActivity extends Activity {

    private final Handler ui = new Handler(Looper.getMainLooper());
    private FrameLayout screen;          // zona video (atingerile se calculează față de ea)
    private SurfaceView video;
    private volatile Surface surface;

    // decodorul video (folosit de firul de rețea; fiecare decodor are firul lui de afișare)
    private MediaCodec decoder;
    private String decMime;
    private int decW, decH;
    private byte[] codecConfig;
    private boolean needKey = true;
    private long pts = 0;
    private volatile String fmtMime;
    private volatile boolean shown = false;
    private TextView overlay;
    private SharedPreferences prefs;

    private volatile boolean active = false;
    private volatile String host;
    private volatile Socket socket;
    private volatile DataOutputStream out;
    private ExecutorService sender;
    private WifiManager.MulticastLock mcLock;
    private WifiManager.WifiLock wifiLock;
    private volatile long lastBeaconAt = 0;
    private boolean dimOn = false;
    private Button dimButton;

    private int frameW = 0, frameH = 0;

    // Touch tracking
    private long downTime;
    private float lastX, lastY;
    private long lastMoveSent;
    private float[] lastRemote;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            // folosește și zona din jurul camerei (decupajul ecranului)
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            getWindow().setAttributes(lp);
        }
        prefs = getSharedPreferences("client", MODE_PRIVATE);
        host = prefs.getString("host", null);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.BLACK);

        FrameLayout frame = new FrameLayout(this);
        screen = frame;
        video = new SurfaceView(this);
        video.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override public void surfaceCreated(SurfaceHolder h) { surface = h.getSurface(); }
            @Override public void surfaceChanged(SurfaceHolder h, int f, int w, int hh) { surface = h.getSurface(); }
            @Override public void surfaceDestroyed(SurfaceHolder h) { surface = null; releaseDecoder(); }
        });
        frame.addView(video, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        frame.setOnTouchListener((v, e) -> onTouch(e));
        frame.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> fitVideo());
        overlay = Ui.text(this, "", 18);
        overlay.setGravity(Gravity.CENTER);
        overlay.setPadding(Ui.dp(this, 24), 0, Ui.dp(this, 24), 0);
        frame.addView(overlay, new FrameLayout.LayoutParams(-1, -1));
        root.addView(frame, new LinearLayout.LayoutParams(-1, 0, 1f));

        LinearLayout bar = new LinearLayout(this);
        bar.setBackgroundColor(Color.rgb(25, 25, 30));
        bar.addView(barButton("◀", () -> sendCmd("K BACK")));
        bar.addView(barButton("●", () -> sendCmd("K HOME")));
        bar.addView(barButton("▢", () -> sendCmd("K RECENTS")));
        bar.addView(barButton("☀", () -> sendCmd("K WAKE")));
        dimButton = barButton("🌙", () -> setDim(!dimOn));
        bar.addView(dimButton);
        bar.addView(barButton("−", () -> sendCmd("K VOLDOWN")));
        bar.addView(barButton("+", () -> sendCmd("K VOLUP")));
        bar.addView(barButton("⚙", this::menu));
        root.addView(bar, new LinearLayout.LayoutParams(-1, Ui.dp(this, 52)));

        setContentView(root);
    }

    /** Ecran complet: ascunde bara de stare și butoanele Android (apar temporar la glisare de pe margine). */
    @SuppressWarnings("deprecation")
    private void hideSystemBars() {
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideSystemBars();
    }

    private Button barButton(String label, Runnable action) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextSize(20);
        b.setTextColor(Color.WHITE);
        b.setBackgroundColor(Color.TRANSPARENT);
        b.setPadding(0, 0, 0, 0);
        b.setOnClickListener(v -> action.run());
        b.setLayoutParams(new LinearLayout.LayoutParams(0, -1, 1f));
        return b;
    }

    @Override
    protected void onResume() {
        super.onResume();
        active = true;
        sender = Executors.newSingleThreadExecutor();
        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
        mcLock = wm.createMulticastLock("RemoteScreen:discover");
        mcLock.setReferenceCounted(false);
        mcLock.acquire();
        // Wi-Fi fără economie cât timp ești în ecran (latență mică pe Android 10+)
        int mode = android.os.Build.VERSION.SDK_INT >= 29 ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
        wifiLock = wm.createWifiLock(mode, "RemoteScreen:client");
        wifiLock.setReferenceCounted(false);
        wifiLock.acquire();
        setOverlay(host == null ? "Caut Note 8 pe Wi-Fi…\n\nPornește partajarea pe el sau atinge ⚙ ca să-i scrii adresa."
                : "Mă conectez la " + host + "…");
        ui.postDelayed(pinger, Proto.PING_MS);
        new Thread(this::discoverLoop, "discover").start();
        new Thread(this::connectLoop, "connect").start();
    }

    @Override
    protected void onPause() {
        super.onPause();
        active = false;
        closeSocket();
        if (sender != null) sender.shutdownNow();
        if (mcLock != null && mcLock.isHeld()) mcLock.release();
        if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        ui.removeCallbacks(pinger);
    }

    /** Semnal de viață spre Note 8, ca să știe că suntem tot aici. */
    private final Runnable pinger = new Runnable() {
        @Override public void run() {
            if (!active) return;
            if (socket != null) sendCmd("P");
            ui.postDelayed(this, Proto.PING_MS);
        }
    };

    private void setDim(boolean on) {
        dimOn = on;
        dimButton.setTextColor(on ? Color.rgb(255, 213, 79) : Color.WHITE);
        if (socket != null) sendCmd(on ? "K DIM 1" : "K DIM 0");
    }

    private void menu() {
        boolean auto = prefs.getBoolean("dim_auto", false);
        String[] items = {
                "Adresa Note 8…",
                "🌙 Întunecă automat la conectare: " + (auto ? "DA" : "NU"),
        };
        new AlertDialog.Builder(this)
                .setTitle("Setări")
                .setItems(items, (d, i) -> {
                    if (i == 0) askAddress();
                    else prefs.edit().putBoolean("dim_auto", !auto).apply();
                })
                .setNegativeButton("Închide", null)
                .show();
    }

    private void setOverlay(String s) {
        ui.post(() -> {
            overlay.setText(s);
            overlay.setVisibility(s == null ? View.GONE : View.VISIBLE);
            overlay.setBackgroundColor(s == null ? Color.TRANSPARENT : Color.argb(170, 0, 0, 0));
        });
    }

    // ---------------------------------------------------------------- network

    /** Listens for the shared phone's beacon so its address is found automatically. */
    private void discoverLoop() {
        try (DatagramSocket ds = new DatagramSocket((java.net.SocketAddress) null)) {
            ds.setReuseAddress(true);
            ds.bind(new InetSocketAddress(Proto.UDP_PORT));
            ds.setSoTimeout(1000);
            byte[] buf = new byte[256];
            while (active) {
                try {
                    DatagramPacket p = new DatagramPacket(buf, buf.length);
                    ds.receive(p);
                    String msg = new String(p.getData(), 0, p.getLength(), StandardCharsets.UTF_8);
                    if (msg.startsWith(Proto.BEACON)) lastBeaconAt = SystemClock.uptimeMillis();
                    if (msg.startsWith(Proto.BEACON) && socket == null) {
                        String ip = p.getAddress().getHostAddress();
                        if (!ip.equals(host)) {
                            host = ip;
                            prefs.edit().putString("host", ip).apply();
                        }
                    }
                } catch (java.net.SocketTimeoutException ignored) {
                }
            }
        } catch (Exception ignored) {
        }
    }

    private void connectLoop() {
        while (active) {
            String h = host;
            if (h == null) {
                SystemClock.sleep(500);
                continue;
            }
            Socket s = new Socket();
            boolean wasConnected = false;
            try {
                setOverlay("Mă conectez la " + h + "…");
                s.connect(new InetSocketAddress(h, Proto.TCP_PORT), 3000);
                s.setTcpNoDelay(true);
                s.setSoTimeout(Proto.TIMEOUT_MS);   // fără semn de la Note 8 = reconectare
                socket = s;
                out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream()));
                wasConnected = true;
                setOverlay("Conectat, aștept imaginea…");
                shown = false;
                needKey = true;
                codecConfig = null;
                // spunem ce știm decoda: H.265 dacă telefonul are decodor, altfel H.264
                sendCmd(hevcDecoder() ? "H hevc,avc" : "H avc");
                if (prefs.getBoolean("dim_auto", false) || dimOn) ui.post(() -> setDim(true));
                DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 256 * 1024));
                byte[] buf = new byte[512 * 1024];
                while (active) {
                    int len = in.readInt();
                    if (len == 0) continue;                       // semnal de viață
                    if (len < 1 || len > 16 * 1024 * 1024) throw new java.io.IOException("bad packet");
                    byte type = in.readByte();
                    int n = len - 1;
                    if (buf.length < n) buf = new byte[n];
                    in.readFully(buf, 0, n);
                    if (type == Proto.T_FORMAT) {
                        java.nio.ByteBuffer bb = java.nio.ByteBuffer.wrap(buf, 0, n);
                        int fw = bb.getInt(), fh = bb.getInt();
                        byte codec = bb.get();
                        fmtMime = codec == Proto.CODEC_HEVC ? MediaFormat.MIMETYPE_VIDEO_HEVC : MediaFormat.MIMETYPE_VIDEO_AVC;
                        codecConfig = null;
                        releaseDecoder();
                        needKey = true;
                        decW = fw;
                        decH = fh;
                        ui.post(() -> { frameW = fw; frameH = fh; fitVideo(); });
                    } else if (type == Proto.T_CONFIG) {
                        codecConfig = java.util.Arrays.copyOf(buf, n);
                        if (decoder != null) queue(codecConfig, codecConfig.length, MediaCodec.BUFFER_FLAG_CODEC_CONFIG, 0);
                    } else if (type == Proto.T_FRAME) {
                        sendCmd("A");                             // confirmare: Note 8 poate trimite mai departe
                        boolean key = buf[0] == 1;
                        if (decoder == null && !ensureDecoder()) { needKey = true; continue; }
                        if (needKey && !key) continue;
                        if (queue(buf, n, 0, 1)) needKey = false;
                        else { needKey = true; sendCmd("R"); }
                    }
                }
            } catch (Exception e) {
                if (active) {
                    boolean beacon = SystemClock.uptimeMillis() - lastBeaconAt < 6000;
                    if (wasConnected) setOverlay("Legătura a căzut. Mă reconectez…");
                    else if (!beacon) setOverlay("Note 8 nu partajează acum.\n\nPornește partajarea pe Note 8 (sau așteaptă repornirea automată).\n\nAtinge ⚙ ca să schimbi adresa.");
                    else setOverlay("Nu ajung la " + h + "\nÎncerc din nou…\n\nAtinge ⚙ ca să schimbi adresa.");
                }
            } finally {
                try { s.close(); } catch (Exception ignored) {}
                socket = null;
                out = null;
                releaseDecoder();
            }
            if (active) SystemClock.sleep(wasConnected ? 300 : 1500);
        }
    }

    // ---------------------------------------------------------------- video

    private static Boolean hevcCache;

    /** Are telefonul ăsta decodor H.265? */
    private static boolean hevcDecoder() {
        if (hevcCache == null) {
            try {
                MediaFormat f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, 1280, 720);
                hevcCache = new MediaCodecList(MediaCodecList.REGULAR_CODECS).findDecoderForFormat(f) != null;
            } catch (Exception e) {
                hevcCache = false;
            }
        }
        return hevcCache;
    }

    /** Creează decodorul când avem formatul și suprafața de afișare. Pe firul de rețea. */
    private boolean ensureDecoder() {
        if (decoder != null) return true;
        Surface surf = surface;
        String mime = fmtMime;
        if (surf == null || !surf.isValid() || mime == null || decW == 0) return false;
        try {
            MediaFormat f = MediaFormat.createVideoFormat(mime, decW, decH);
            if (android.os.Build.VERSION.SDK_INT >= 30) f.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
            f.setInteger(MediaFormat.KEY_PRIORITY, 0);
            MediaCodec c = MediaCodec.createDecoderByType(mime);
            c.configure(f, surf, null, 0);
            c.start();
            decoder = c;
            decMime = mime;
            pts = 0;
            needKey = true;
            if (codecConfig != null) queue(codecConfig, codecConfig.length, MediaCodec.BUFFER_FLAG_CODEC_CONFIG, 0);
            sendCmd("R");                                         // vrem un cadru complet de la care să pornim
            new Thread(() -> renderLoop(c), "render").start();
            return true;
        } catch (Exception e) {
            setOverlay("Nu pot porni decodorul video: " + e.getMessage());
            return false;
        }
    }

    /** Pune un pachet în decodor. false = n-a încăput (decodorul e în urmă) sau eroare. */
    private boolean queue(byte[] data, int len, int flags, int skip) {
        MediaCodec c = decoder;
        if (c == null) return false;
        try {
            int idx = c.dequeueInputBuffer(100_000);
            if (idx < 0) return false;
            java.nio.ByteBuffer in = c.getInputBuffer(idx);
            in.clear();
            in.put(data, skip, len - skip);
            pts += 1_000_000L / Proto.FPS;
            c.queueInputBuffer(idx, 0, len - skip, pts, flags);
            return true;
        } catch (Exception e) {
            releaseDecoder();
            return false;
        }
    }

    /** Afișează fiecare cadru decodat imediat ce e gata. */
    private void renderLoop(MediaCodec c) {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (active) {
            try {
                int idx = c.dequeueOutputBuffer(info, 20_000);
                if (idx >= 0) {
                    c.releaseOutputBuffer(idx, true);
                    if (!shown) { shown = true; setOverlay(null); }
                }
            } catch (Exception e) {
                return;   // decodorul a fost oprit
            }
        }
    }

    private void releaseDecoder() {
        MediaCodec c = decoder;
        decoder = null;
        decMime = null;
        if (c != null) {
            try { c.stop(); } catch (Exception ignored) {}
            try { c.release(); } catch (Exception ignored) {}
        }
    }

    /** Video-ul în centru, cu proporțiile ecranului Note 8. */
    private void fitVideo() {
        if (frameW == 0 || frameH == 0 || screen.getWidth() == 0) return;
        float vw = screen.getWidth(), vh = screen.getHeight();
        float scale = Math.min(vw / frameW, vh / frameH);
        int w = Math.round(frameW * scale), h = Math.round(frameH * scale);
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) video.getLayoutParams();
        if (lp.width != w || lp.height != h) {
            lp.width = w;
            lp.height = h;
            lp.gravity = Gravity.CENTER;
            video.setLayoutParams(lp);
        }
    }

    private void closeSocket() {
        Socket s = socket;
        if (s != null) try { s.close(); } catch (Exception ignored) {}
    }

    private void sendCmd(String cmd) {
        ExecutorService ex = sender;
        if (ex == null || ex.isShutdown()) return;
        ex.execute(() -> {
            DataOutputStream o = out;
            if (o == null) return;
            try {
                o.writeUTF(cmd);
                o.flush();
            } catch (Exception ignored) {}
        });
    }

    private void askAddress() {
        EditText et = new EditText(this);
        et.setInputType(InputType.TYPE_CLASS_PHONE);
        et.setHint("e.g. 192.168.1.50");
        if (host != null) et.setText(host);
        new AlertDialog.Builder(this)
                .setTitle("Adresa Note 8")
                .setMessage("Apare pe Note 8, în ecranul de partajare.")
                .setView(et)
                .setPositiveButton("Conectează", (d, w) -> {
                    String ip = et.getText().toString().trim();
                    if (ip.isEmpty()) return;
                    host = ip;
                    prefs.edit().putString("host", ip).apply();
                    closeSocket();
                })
                .setNegativeButton("Renunță", null)
                .show();
    }

    // ---------------------------------------------------------------- touch

    /** Converts a touch on the image into 0..1 coordinates of the remote screen. */
    private float[] toRemote(float x, float y) {
        if (frameW == 0 || frameH == 0) return null;
        float vw = screen.getWidth(), vh = screen.getHeight();
        float scale = Math.min(vw / frameW, vh / frameH);
        float dx = (vw - frameW * scale) / 2f, dy = (vh - frameH * scale) / 2f;
        float nx = (x - dx) / (frameW * scale), ny = (y - dy) / (frameH * scale);
        return new float[]{Math.max(0, Math.min(1, nx)), Math.max(0, Math.min(1, ny)),
                (nx >= 0 && nx <= 1 && ny >= 0 && ny <= 1) ? 1 : 0};
    }

    private static String pt(String c, float[] p) {
        return String.format(Locale.US, "%s %.4f,%.4f", c, p[0], p[1]);
    }

    /** Atingere în timp real: apăsarea, fiecare mișcare și ridicarea pleacă imediat spre Note 8. */
    private boolean onTouch(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                float[] p = toRemote(e.getX(), e.getY());
                if (p == null || p[2] == 0 || socket == null) return false;
                sendCmd(pt("D", p));
                lastRemote = p;
                lastX = e.getX();
                lastY = e.getY();
                lastMoveSent = SystemClock.uptimeMillis();
                return true;
            }
            case MotionEvent.ACTION_MOVE: {
                if (lastRemote == null) return true;
                long now = SystemClock.uptimeMillis();
                if (now - lastMoveSent >= 16 && Math.hypot(e.getX() - lastX, e.getY() - lastY) >= Ui.dp(this, 2)) {
                    float[] p = toRemote(e.getX(), e.getY());
                    if (p != null) {
                        sendCmd(pt("M", p));
                        lastRemote = p;
                    }
                    lastX = e.getX();
                    lastY = e.getY();
                    lastMoveSent = now;
                }
                return true;
            }
            case MotionEvent.ACTION_UP: {
                if (lastRemote == null) return true;
                float[] p = toRemote(e.getX(), e.getY());
                sendCmd(pt("U", p != null ? p : lastRemote));
                lastRemote = null;
                return true;
            }
            case MotionEvent.ACTION_CANCEL:
                if (lastRemote != null) sendCmd(pt("U", lastRemote));
                lastRemote = null;
                return true;
            default:
                return true;
        }
    }

    // ---------------------------------------------------------------- keys

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (socket != null) {
            if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) { sendCmd("K VOLUP"); return true; }
            if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) { sendCmd("K VOLDOWN"); return true; }
        }
        return super.onKeyDown(keyCode, event);
    }
}
