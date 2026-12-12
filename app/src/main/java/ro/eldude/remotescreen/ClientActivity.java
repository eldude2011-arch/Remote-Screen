package ro.eldude.remotescreen;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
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
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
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
import java.util.ArrayList;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Runs on the controlling phone: shows the other screen and sends touches. */
public class ClientActivity extends Activity {

    private final Handler ui = new Handler(Looper.getMainLooper());
    private ImageView screen;
    private TextView overlay;
    private SharedPreferences prefs;

    private volatile boolean active = false;
    private volatile String host;
    private volatile Socket socket;
    private volatile DataOutputStream out;
    private ExecutorService sender;
    private WifiManager.MulticastLock mcLock;

    private int frameW = 0, frameH = 0;

    // Touch tracking
    private final ArrayList<float[]> stroke = new ArrayList<>();
    private long downTime;
    private float lastX, lastY;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        prefs = getSharedPreferences("client", MODE_PRIVATE);
        host = prefs.getString("host", null);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.BLACK);

        FrameLayout frame = new FrameLayout(this);
        screen = new ImageView(this);
        screen.setScaleType(ImageView.ScaleType.FIT_CENTER);
        screen.setOnTouchListener((v, e) -> onTouch(e));
        frame.addView(screen, new FrameLayout.LayoutParams(-1, -1));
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
        bar.addView(barButton("−", () -> sendCmd("K VOLDOWN")));
        bar.addView(barButton("+", () -> sendCmd("K VOLUP")));
        bar.addView(barButton("⚙", this::askAddress));
        root.addView(bar, new LinearLayout.LayoutParams(-1, Ui.dp(this, 52)));

        setContentView(root);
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
        setOverlay(host == null ? "Looking for the Note 8 on Wi-Fi…\n\nStart sharing on it, or tap ⚙ to type its address."
                : "Connecting to " + host + "…");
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
            try {
                setOverlay("Connecting to " + h + "…");
                s.connect(new InetSocketAddress(h, Proto.TCP_PORT), 3000);
                s.setTcpNoDelay(true);
                socket = s;
                out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream()));
                setOverlay("Connected, waiting for the picture…");
                DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 128 * 1024));
                byte[] buf = new byte[256 * 1024];
                boolean first = true;
                while (active) {
                    int len = in.readInt();
                    if (len <= 0 || len > 8 * 1024 * 1024) throw new java.io.IOException("bad frame");
                    if (buf.length < len) buf = new byte[len];
                    in.readFully(buf, 0, len);
                    Bitmap bmp = BitmapFactory.decodeByteArray(buf, 0, len);
                    if (bmp == null) continue;
                    if (first) { setOverlay(null); first = false; }
                    ui.post(() -> {
                        frameW = bmp.getWidth();
                        frameH = bmp.getHeight();
                        screen.setImageBitmap(bmp);
                    });
                }
            } catch (Exception e) {
                if (active) setOverlay("Can't reach " + h + "\nRetrying… (is sharing started on the Note 8?)\n\nTap ⚙ to change the address.");
            } finally {
                try { s.close(); } catch (Exception ignored) {}
                socket = null;
                out = null;
            }
            if (active) SystemClock.sleep(1500);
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
                .setTitle("Note 8 address")
                .setMessage("Shown on the Note 8 under \"Share this screen\".")
                .setView(et)
                .setPositiveButton("Connect", (d, w) -> {
                    String ip = et.getText().toString().trim();
                    if (ip.isEmpty()) return;
                    host = ip;
                    prefs.edit().putString("host", ip).apply();
                    closeSocket();
                })
                .setNegativeButton("Cancel", null)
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

    private boolean onTouch(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                stroke.clear();
                float[] p = toRemote(e.getX(), e.getY());
                if (p == null || p[2] == 0) return false;
                stroke.add(p);
                downTime = e.getEventTime();
                lastX = e.getX();
                lastY = e.getY();
                return true;
            }
            case MotionEvent.ACTION_MOVE: {
                if (stroke.isEmpty()) return true;
                float min = Ui.dp(this, 6);
                if (Math.hypot(e.getX() - lastX, e.getY() - lastY) >= min) {
                    float[] p = toRemote(e.getX(), e.getY());
                    if (p != null) stroke.add(p);
                    lastX = e.getX();
                    lastY = e.getY();
                }
                return true;
            }
            case MotionEvent.ACTION_UP: {
                if (stroke.isEmpty()) return true;
                float[] p = toRemote(e.getX(), e.getY());
                if (p != null && stroke.size() > 1) stroke.add(p);
                long dur = e.getEventTime() - downTime;
                if (stroke.size() == 1) dur = dur >= 500 ? Math.max(dur, 700) : 50; // tap or long-press
                else dur = Math.max(80, Math.min(dur, 3000));
                sendCmd(buildGesture(dur));
                stroke.clear();
                return true;
            }
            case MotionEvent.ACTION_CANCEL:
                stroke.clear();
                return true;
            default:
                return true;
        }
    }

    private String buildGesture(long dur) {
        int n = stroke.size();
        int step = Math.max(1, (int) Math.ceil(n / 40.0));
        StringBuilder sb = new StringBuilder("G ").append(dur).append(' ');
        for (int i = 0; i < n; i += step) appendPoint(sb, stroke.get(i));
        if ((n - 1) % step != 0) appendPoint(sb, stroke.get(n - 1));
        sb.setLength(sb.length() - 1);
        return sb.toString();
    }

    private static void appendPoint(StringBuilder sb, float[] p) {
        sb.append(String.format(Locale.US, "%.4f,%.4f;", p[0], p[1]));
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
