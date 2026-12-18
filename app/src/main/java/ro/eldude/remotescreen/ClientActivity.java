package ro.eldude.remotescreen;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaCodec;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Rulează pe telefonul tău: afișează video-ul de pe Note 8 și trimite atingerile. */
public class ClientActivity extends Activity {

    private final Handler ui = new Handler(Looper.getMainLooper());
    private SharedPreferences prefs;

    // ---- interfață
    private FrameLayout root;
    private FrameLayout screen;          // zona video (atingerile se calculează față de ea)
    private SurfaceView video;
    private volatile Surface surface;
    private TextView overlay, indicator;
    private LinearLayout bar;
    private TextView floatBtn;
    private View lip;
    private LinearLayout keyRow;
    private EditText keyInput;
    private boolean barShown = true;

    // ---- decodorul video (folosit de firul de rețea; fiecare decodor are firul lui de afișare)
    private MediaCodec decoder;
    private int decW, decH;
    private byte[] codecConfig;
    private boolean needKey = true;
    private long pts = 0;
    private volatile String fmtMime;
    private volatile boolean shown = false;

    // ---- legătura
    private volatile boolean active = false;
    private volatile Link link;
    private ExecutorService sender;
    private WifiManager.MulticastLock mcLock;
    private WifiManager.WifiLock wifiLock;
    private volatile long lastBeaconAt = 0;
    private boolean dimOn = false;
    private volatile boolean sentFast = false;
    private ConnectivityManager.NetworkCallback netCb;
    private boolean askedCode = false;

    // ---- indicator
    private volatile int framesShown = 0;
    private volatile long bytesIn = 0;
    private volatile long rttMs = -1;
    private int lastFrames = 0;
    private long lastBytes = 0;

    // ---- imaginea: dreptunghiul de bază (fără zoom) și zoom-ul
    private int frameW = 0, frameH = 0;
    private float bx, by, bw, bh;
    private float zoom = 1f, tx = 0f, ty = 0f;

    // ---- atingere
    private float lastX, lastY;
    private long lastMoveSent;
    private float[] lastRemote;
    private boolean pinching = false, ignoreUntilUp = false;
    private float pinchSpan, pinchFx, pinchFy;
    private float downX, downY;
    private boolean downPending = false;

    // ---- clipboard
    private String lastClipSent = null, lastClipReceived = null;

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
        prefs = Link.prefs(this);

        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        screen = new FrameLayout(this);
        video = new SurfaceView(this);
        video.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override public void surfaceCreated(SurfaceHolder h) { surface = h.getSurface(); }
            @Override public void surfaceChanged(SurfaceHolder h, int f, int w, int hh) { surface = h.getSurface(); }
            @Override public void surfaceDestroyed(SurfaceHolder h) { surface = null; releaseDecoder(); }
        });
        screen.addView(video, new FrameLayout.LayoutParams(-1, -1, Gravity.TOP | Gravity.START));
        screen.setOnTouchListener((v, e) -> onTouch(e));
        screen.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (r - l != or - ol || b - t != ob - ot) { fitVideo(); placeFloat(); placeLip(); }
        });
        overlay = Ui.text(this, "", 18);
        overlay.setGravity(Gravity.CENTER);
        overlay.setPadding(Ui.dp(this, 24), 0, Ui.dp(this, 24), 0);
        screen.addView(overlay, new FrameLayout.LayoutParams(-1, -1));

        indicator = Ui.text(this, "", 11);
        indicator.setTextColor(Color.rgb(200, 230, 201));
        indicator.setBackgroundColor(Color.argb(140, 0, 0, 0));
        indicator.setPadding(Ui.dp(this, 6), Ui.dp(this, 3), Ui.dp(this, 6), Ui.dp(this, 3));
        FrameLayout.LayoutParams ilp = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.START);
        ilp.setMargins(Ui.dp(this, 6), Ui.dp(this, 6), 0, 0);
        screen.addView(indicator, ilp);

        root.addView(screen, new FrameLayout.LayoutParams(-1, -1));

        buildKeyRow();
        root.addView(keyRow, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP));

        lip = new View(this);
        lip.setOnTouchListener((v, e) -> onLipTouch(e));
        root.addView(lip);

        floatBtn = Ui.text(this, "☰", 20);
        floatBtn.setGravity(Gravity.CENTER);
        floatBtn.setOnTouchListener((v, e) -> onFloatTouch(e));
        root.addView(floatBtn);

        setContentView(root);
        applyBarMode();
        applyFeatures();
        App.showCrashIfAny(this);
    }

    // ---------------------------------------------------------------- ecran complet

    /** Ascunde bara de stare și butoanele Android (apar temporar la glisare de pe margine). */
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
        if (hasFocus) {
            hideSystemBars();
            ui.postDelayed(this::sendClipboardIfChanged, 300);   // clipboard-ul se poate citi doar cu fereastra activă
        }
    }

    // ---------------------------------------------------------------- bara de butoane

    private int mode() { return prefs.getInt("bar_mode", 0); }       // 0 fixă, 1 buton plutitor, 2 margine
    private int edge() { return prefs.getInt("bar_edge", 0); }       // 0 dreapta, 1 stânga, 2 sus, 3 jos
    private int barSize() { return Ui.dp(this, prefs.getInt("bar_size", 52)); }

    private Button barButton(String label, Runnable action) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextSize(Math.max(12, prefs.getInt("bar_size", 52) * 0.38f));
        b.setTextColor(Color.WHITE);
        b.setBackgroundColor(Color.TRANSPARENT);
        b.setPadding(0, 0, 0, 0);
        b.setOnClickListener(v -> {
            action.run();
            if (mode() != 0) scheduleBarHide();
        });
        return b;
    }

    /** Construiește bara după setări: ▢ ● ◀ (⌨) ⚙, orizontală sau verticală. */
    private void applyBarMode() {
        if (bar != null) root.removeView(bar);
        int m = mode();
        boolean vertical = m == 2 && (edge() == 0 || edge() == 1);
        bar = new LinearLayout(this);
        bar.setOrientation(vertical ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        bar.setBackgroundColor(m == 0 ? Color.rgb(25, 25, 30) : Color.argb(225, 25, 25, 30));
        List<Button> bs = new ArrayList<>();
        bs.add(barButton("▢", () -> sendCmd("K RECENTS")));
        bs.add(barButton("●", () -> sendCmd("K HOME")));
        bs.add(barButton("◀", () -> sendCmd("K BACK")));
        if (prefs.getBoolean("f_keyboard", false)) bs.add(barButton("⌨", this::toggleKeyboard));
        bs.add(barButton("⚙", this::menu));
        for (Button b : bs) {
            bar.addView(b, vertical ? new LinearLayout.LayoutParams(-1, 0, 1f) : new LinearLayout.LayoutParams(0, -1, 1f));
        }
        FrameLayout.LayoutParams lp;
        int s = barSize();
        if (m == 0) lp = new FrameLayout.LayoutParams(-1, s, Gravity.BOTTOM);
        else if (m == 1) lp = new FrameLayout.LayoutParams(-1, s, Gravity.BOTTOM);
        else {
            switch (edge()) {
                case 0: lp = new FrameLayout.LayoutParams(s, -1, Gravity.END); break;
                case 1: lp = new FrameLayout.LayoutParams(s, -1, Gravity.START); break;
                case 2: lp = new FrameLayout.LayoutParams(-1, s, Gravity.TOP); break;
                default: lp = new FrameLayout.LayoutParams(-1, s, Gravity.BOTTOM); break;
            }
            if (vertical) { lp.topMargin = Ui.dp(this, 40); lp.bottomMargin = Ui.dp(this, 40); }
        }
        root.addView(bar, lp);

        FrameLayout.LayoutParams slp = (FrameLayout.LayoutParams) screen.getLayoutParams();
        slp.bottomMargin = m == 0 ? s : 0;
        screen.setLayoutParams(slp);

        barShown = m == 0;
        bar.setVisibility(barShown ? View.VISIBLE : View.GONE);
        floatBtn.setVisibility(m == 1 ? View.VISIBLE : View.GONE);
        lip.setVisibility(m == 2 ? View.VISIBLE : View.GONE);
        placeFloat();
        placeLip();
        floatBtn.bringToFront();
        lip.bringToFront();
        bar.bringToFront();
        keyRow.bringToFront();
        if (panel != null) panel.bringToFront();
    }

    private final Runnable hideBar = () -> {
        if (mode() == 0) return;
        barShown = false;
        bar.setVisibility(View.GONE);
        if (mode() == 1) floatBtn.setVisibility(View.VISIBLE);
    };

    private void showBar() {
        barShown = true;
        bar.setVisibility(View.VISIBLE);
        bar.bringToFront();
        scheduleBarHide();
    }

    private void scheduleBarHide() {
        ui.removeCallbacks(hideBar);
        ui.postDelayed(hideBar, prefs.getInt("bar_autohide", 4) * 1000L);
    }

    // ---- butonul plutitor: îl muți cu degetul, o atingere scoate bara

    private float fdX, fdY, fStartX, fStartY;
    private boolean fDrag;

    private void placeFloat() {
        if (floatBtn == null || root.getWidth() == 0) return;
        int size = Ui.dp(this, prefs.getInt("float_size", 48));
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(size, size, Gravity.TOP | Gravity.START);
        lp.leftMargin = (int) ((root.getWidth() - size) * prefs.getFloat("float_x", 0.92f));
        lp.topMargin = (int) ((root.getHeight() - size) * prefs.getFloat("float_y", 0.75f));
        floatBtn.setLayoutParams(lp);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(Color.argb(200, 40, 40, 48));
        bg.setStroke(Ui.dp(this, 1), Color.argb(160, 255, 255, 255));
        floatBtn.setBackground(bg);
        floatBtn.setAlpha(prefs.getInt("float_alpha", 70) / 100f);
    }

    private boolean onFloatTouch(MotionEvent e) {
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) floatBtn.getLayoutParams();
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                fdX = e.getRawX(); fdY = e.getRawY();
                fStartX = lp.leftMargin; fStartY = lp.topMargin;
                fDrag = false;
                return true;
            case MotionEvent.ACTION_MOVE: {
                float dx = e.getRawX() - fdX, dy = e.getRawY() - fdY;
                if (!fDrag && Math.hypot(dx, dy) > ViewConfiguration.get(this).getScaledTouchSlop()) fDrag = true;
                if (fDrag) {
                    lp.leftMargin = (int) Math.max(0, Math.min(root.getWidth() - floatBtn.getWidth(), fStartX + dx));
                    lp.topMargin = (int) Math.max(0, Math.min(root.getHeight() - floatBtn.getHeight(), fStartY + dy));
                    floatBtn.setLayoutParams(lp);
                }
                return true;
            }
            case MotionEvent.ACTION_UP:
                if (fDrag) {
                    prefs.edit()
                            .putFloat("float_x", lp.leftMargin / (float) Math.max(1, root.getWidth() - floatBtn.getWidth()))
                            .putFloat("float_y", lp.topMargin / (float) Math.max(1, root.getHeight() - floatBtn.getHeight()))
                            .apply();
                } else if (barShown) {
                    hideBar.run();
                } else {
                    showBar();
                }
                return true;
            default:
                return true;
        }
    }

    // ---- buza de pe margine: o tragi spre interior (sau o atingi) și apare bara

    private float lipDX, lipDY;
    private boolean lipOpened;

    private int mm(float v) {
        return Math.max(1, Math.round(v * getResources().getDisplayMetrics().xdpi / 25.4f));
    }

    private void placeLip() {
        if (lip == null || root.getWidth() == 0) return;
        int thick = mm(prefs.getInt("lip_mm", 2));
        int lenMode = prefs.getInt("lip_len", 1);                  // 0 treime, 1 jumătate, 2 toată
        float frac = lenMode == 0 ? 1 / 3f : lenMode == 1 ? 0.5f : 1f;
        int e = edge();
        boolean side = e == 0 || e == 1;
        int len = (int) ((side ? root.getHeight() : root.getWidth()) * frac);
        FrameLayout.LayoutParams lp;
        switch (e) {
            case 0: lp = new FrameLayout.LayoutParams(thick, len, Gravity.END | Gravity.CENTER_VERTICAL); break;
            case 1: lp = new FrameLayout.LayoutParams(thick, len, Gravity.START | Gravity.CENTER_VERTICAL); break;
            case 2: lp = new FrameLayout.LayoutParams(len, thick, Gravity.TOP | Gravity.CENTER_HORIZONTAL); break;
            default: lp = new FrameLayout.LayoutParams(len, thick, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL); break;
        }
        lip.setLayoutParams(lp);
        int a = Math.round(prefs.getInt("lip_alpha", 35) * 2.55f);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.argb(a, 255, 255, 255));
        bg.setCornerRadius(thick / 2f);
        lip.setBackground(bg);
    }

    private boolean onLipTouch(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                lipDX = e.getRawX(); lipDY = e.getRawY();
                lipOpened = false;
                return true;
            case MotionEvent.ACTION_MOVE: {
                float dx = e.getRawX() - lipDX, dy = e.getRawY() - lipDY;
                float inward;
                switch (edge()) {
                    case 0: inward = -dx; break;
                    case 1: inward = dx; break;
                    case 2: inward = dy; break;
                    default: inward = -dy; break;
                }
                if (!lipOpened && inward > mm(8)) { lipOpened = true; showBar(); }
                return true;
            }
            case MotionEvent.ACTION_UP:
                if (!lipOpened && Math.hypot(e.getRawX() - lipDX, e.getRawY() - lipDY) < mm(3)) {
                    if (barShown) hideBar.run(); else showBar();
                }
                return true;
            default:
                return true;
        }
    }

    // ---------------------------------------------------------------- funcții opționale

    private void applyFeatures() {
        indicator.setVisibility(prefs.getBoolean("f_indicator", false) ? View.VISIBLE : View.GONE);
        if (!prefs.getBoolean("f_keyboard", false)) keyRow.setVisibility(View.GONE);
        if (!prefs.getBoolean("f_zoom", false)) { zoom = 1f; tx = 0; ty = 0; applyVideoRect(); }
    }

    // ---- tastatura telefonului tău

    private final Runnable sendText = () -> sendCmd("T " + keyInput.getText());

    private void buildKeyRow() {
        keyRow = new LinearLayout(this);
        keyRow.setOrientation(LinearLayout.HORIZONTAL);
        keyRow.setBackgroundColor(Color.argb(235, 30, 30, 36));
        keyRow.setPadding(Ui.dp(this, 6), Ui.dp(this, 4), Ui.dp(this, 6), Ui.dp(this, 4));
        keyRow.setVisibility(View.GONE);
        keyInput = new EditText(this);
        keyInput.setTextColor(Color.WHITE);
        keyInput.setHintTextColor(Color.GRAY);
        keyInput.setHint("Scrie aici → apare în câmpul selectat pe Note 8");
        keyInput.setSingleLine(true);
        keyInput.setInputType(InputType.TYPE_CLASS_TEXT);
        keyInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) {
                ui.removeCallbacks(sendText);
                ui.postDelayed(sendText, 150);
            }
        });
        keyInput.setOnEditorActionListener((v, id, ev) -> { enterKey(); return true; });
        keyRow.addView(keyInput, new LinearLayout.LayoutParams(0, -2, 1f));
        Button enter = Ui.button(this, "↵");
        enter.setLayoutParams(new LinearLayout.LayoutParams(Ui.dp(this, 52), -2));
        enter.setOnClickListener(v -> enterKey());
        keyRow.addView(enter);
        Button close = Ui.button(this, "✕");
        close.setLayoutParams(new LinearLayout.LayoutParams(Ui.dp(this, 52), -2));
        close.setOnClickListener(v -> toggleKeyboard());
        keyRow.addView(close);
    }

    private void enterKey() {
        ui.removeCallbacks(sendText);
        sendText.run();
        sendCmd("E");
        if (!prefs.getBoolean("enter_hint_shown", false)) {
            prefs.edit().putBoolean("enter_hint_shown", true).apply();
            Toast.makeText(this, "Enter merge doar dacă Note 8 are Android 11+. Pe Android 9 atinge sugestia sau butonul de căutare din imagine.",
                    Toast.LENGTH_LONG).show();
        }
    }

    private void toggleKeyboard() {
        InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (keyRow.getVisibility() == View.VISIBLE) {
            keyRow.setVisibility(View.GONE);
            imm.hideSoftInputFromWindow(keyInput.getWindowToken(), 0);
            hideSystemBars();
        } else {
            keyInput.setText("");
            ui.removeCallbacks(sendText);
            keyRow.setVisibility(View.VISIBLE);
            keyRow.bringToFront();
            keyInput.requestFocus();
            ui.postDelayed(() -> imm.showSoftInput(keyInput, InputMethodManager.SHOW_IMPLICIT), 100);
            if (!prefs.getBoolean("kb_hint_shown", false)) {
                prefs.edit().putBoolean("kb_hint_shown", true).apply();
                Toast.makeText(this, "Atinge întâi câmpul de text pe Note 8. Ce scrii aici înlocuiește textul din el.",
                        Toast.LENGTH_LONG).show();
            }
        }
    }

    // ---- clipboard comun

    private void sendClipboardIfChanged() {
        if (!prefs.getBoolean("f_clip", false) || link == null) return;
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            ClipData cd = cm.getPrimaryClip();
            if (cd == null || cd.getItemCount() == 0) return;
            CharSequence cs = cd.getItemAt(0).coerceToText(this);
            if (cs == null) return;
            String t = cs.toString();
            if (t.isEmpty() || t.equals(lastClipSent) || t.equals(lastClipReceived)) return;
            if (t.length() > 8000) t = t.substring(0, 8000);
            lastClipSent = t;
            sendCmd("CB " + t);
        } catch (Exception ignored) {}
    }

    private void onClipFromHost(String t) {
        ui.post(() -> {
            try {
                lastClipReceived = t;
                ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                cm.setPrimaryClip(ClipData.newPlainText("Note 8", t));
                if (android.os.Build.VERSION.SDK_INT < 33) Toast.makeText(this, "Copiat de pe Note 8", Toast.LENGTH_SHORT).show();
            } catch (Exception ignored) {}
        });
    }

    // ---- indicator de conexiune

    private final Runnable indicatorTick = new Runnable() {
        @Override public void run() {
            if (!active) return;
            if (prefs.getBoolean("f_indicator", false)) {
                Link l = link;
                if (l != null) sendCmd("Y " + SystemClock.uptimeMillis());
                int f = framesShown - lastFrames;
                long b = bytesIn - lastBytes;
                lastFrames = framesShown;
                lastBytes = bytesIn;
                if (l == null) indicator.setText("neconectat");
                else {
                    String codec = MediaFormat.MIMETYPE_VIDEO_HEVC.equals(fmtMime) ? "H.265" : "H.264";
                    indicator.setText(String.format(Locale.US, "%s · %s ms · %d fps · %.1f Mb/s · %s · %s",
                            l.viaTailscale ? "Tailscale" : "Acasă",
                            rttMs < 0 ? "?" : String.valueOf(rttMs), f, b * 8 / 1e6, codec,
                            sentFast ? "Răspuns" : "Imagine"));
                }
            }
            ui.postDelayed(this, 1000);
        }
    };

    // ---------------------------------------------------------------- ciclul de viață

    @Override
    protected void onResume() {
        super.onResume();
        active = true;
        askedCode = false;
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
        setOverlay(Link.candidates(this, true).isEmpty()
                ? "Caut Note 8 pe Wi-Fi…\n\nPornește partajarea pe el sau atinge ⚙ ca să-i scrii adresa."
                : "Mă conectez la Note 8…");
        ui.postDelayed(pinger, Proto.PING_MS);
        ui.postDelayed(indicatorTick, 1000);
        watchNetwork(true);
        new Thread(this::discoverLoop, "discover").start();
        new Thread(this::connectLoop, "connect").start();
        if (prefs.getBoolean("music_notif", false) && !MusicService.running) MusicService.start(this);
        Updater.check(this, false);
    }

    @Override
    protected void onPause() {
        super.onPause();
        active = false;
        closeLink();
        if (sender != null) sender.shutdownNow();
        if (mcLock != null && mcLock.isHeld()) mcLock.release();
        if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        ui.removeCallbacks(pinger);
        ui.removeCallbacks(indicatorTick);
        watchNetwork(false);
    }

    /** Semnal de viață spre Note 8, ca să știe că suntem tot aici. */
    private final Runnable pinger = new Runnable() {
        @Override public void run() {
            if (!active) return;
            if (link != null) sendCmd("P");
            ui.postDelayed(this, Proto.PING_MS);
        }
    };

    /** Când treci de pe Wi-Fi pe date (sau invers), prioritatea „automat” se schimbă din mers. */
    private void watchNetwork(boolean on) {
        ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        try {
            if (on) {
                netCb = new ConnectivityManager.NetworkCallback() {
                    @Override public void onCapabilitiesChanged(Network n, NetworkCapabilities c) { ui.post(() -> updatePriority()); }
                    @Override public void onLost(Network n) { ui.post(() -> updatePriority()); }
                };
                cm.registerDefaultNetworkCallback(netCb);
            } else if (netCb != null) {
                cm.unregisterNetworkCallback(netCb);
                netCb = null;
            }
        } catch (Exception ignored) {}
    }

    private void updatePriority() {
        boolean f = Link.responseMode(this);
        if (f != sentFast && link != null) {
            sentFast = f;
            sendCmd("Q " + (f ? 1 : 0));
            ClientLog.add(this, "Prioritate: " + (f ? "Răspuns" : "Imagine"));
        }
    }

    private void setDim(boolean on) {
        dimOn = on;
        if (link != null) sendCmd(on ? "K DIM 1" : "K DIM 0");
    }

    private void setOverlay(String s) {
        ui.post(() -> {
            overlay.setText(s);
            overlay.setVisibility(s == null ? View.GONE : View.VISIBLE);
            overlay.setBackgroundColor(s == null ? Color.TRANSPARENT : Color.argb(170, 0, 0, 0));
        });
    }

    // ---------------------------------------------------------------- panoul de setări ⚙
    //
    // Rămâne deschis cât schimbi setări; comutatoarele arată starea fiecărei setări.
    // Se închide cu ✕, atingând în afara lui sau cu butonul Înapoi.

    private FrameLayout panel;
    private ScrollView panelScroll;
    private LinearLayout panelBody;
    private static final int ACCENT = Color.rgb(46, 125, 50);     // verde = pornit / ales

    private void menu() {
        if (panel != null) { closePanel(); return; }
        panel = new FrameLayout(this);
        panel.setBackgroundColor(Color.argb(110, 0, 0, 0));
        panel.setOnClickListener(v -> closePanel());
        panelScroll = new ScrollView(this);
        panelScroll.setBackgroundColor(Color.rgb(28, 28, 34));
        panelScroll.setClickable(true);                       // atingerile pe panou nu-l închid
        panelBody = new LinearLayout(this);
        panelBody.setOrientation(LinearLayout.VERTICAL);
        int p = Ui.dp(this, 16);
        panelBody.setPadding(p, p, p, Ui.dp(this, 32));
        panelScroll.addView(panelBody);
        int w = Math.min(Ui.dp(this, 380), (int) (root.getWidth() * 0.92f));
        panel.addView(panelScroll, new FrameLayout.LayoutParams(w, -1, Gravity.END));
        root.addView(panel, new FrameLayout.LayoutParams(-1, -1));
        buildPanel();
    }

    private void closePanel() {
        if (panel == null) return;
        root.removeView(panel);
        panel = null;
        hideSystemBars();
    }

    @Override
    public void onBackPressed() {
        if (panel != null) closePanel();
        else super.onBackPressed();
    }

    /** Reface conținutul (ex. după ce schimbi modul barei), păstrând locul din listă. */
    private void rebuildPanel() {
        if (panel == null) return;
        int y = panelScroll.getScrollY();
        buildPanel();
        panelScroll.post(() -> panelScroll.scrollTo(0, y));
    }

    private void buildPanel() {
        LinearLayout b = panelBody;
        b.removeAllViews();

        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = Ui.text(this, "Setări", 22);
        head.addView(title, new LinearLayout.LayoutParams(0, -2, 1f));
        TextView close = Ui.text(this, "✕", 22);
        close.setPadding(Ui.dp(this, 12), Ui.dp(this, 4), Ui.dp(this, 4), Ui.dp(this, 4));
        close.setOnClickListener(v -> closePanel());
        head.addView(close);
        b.addView(head);

        // ---- Conexiune
        section(b, "Conexiune");
        Link l = link;
        b.addView(info(l == null ? "Neconectat"
                : (l.viaTailscale ? "Prin Tailscale" : "Acasă (Wi-Fi)") + " · " + l.address
                  + "\nNote 8: v" + l.hostVersion + " · telefonul ăsta: v" + BuildInfo.version(this)));
        b.addView(action("Adrese Note 8 (acasă / Tailscale)…", this::askAddresses));
        b.addView(action("Cod de împerechere: " + (prefs.getString("pair_code", "").isEmpty() ? "fără" : "setat") + "…", this::askCode));
        segmented(b, "Prioritate", new String[]{"Imagine", "Răspuns"}, prefs.getBoolean("prio_response", false) ? 1 : 0, i -> {
            prefs.edit().putBoolean("prio_response", i == 1).apply();
            updatePriority();
        });
        toggle(b, "Răspuns automat pe date mobile", "prio_auto_mobile", true, this::updatePriority);

        // ---- Bara de butoane
        section(b, "Bara de butoane");
        segmented(b, "Mod", new String[]{"Fixă", "Plutitor", "Margine"}, mode(), i -> {
            prefs.edit().putInt("bar_mode", i).apply();
            applyBarMode();
            rebuildPanel();
        });
        seek(b, mode() == 2 && (edge() == 0 || edge() == 1) ? "Lățimea barei" : "Înălțimea barei",
                "bar_size", 52, 32, 64, v -> v + " dp", this::applyBarMode);
        if (mode() == 1) {
            seek(b, "Mărimea butonului", "float_size", 48, 32, 72, v -> v + " dp", this::placeFloat);
            seek(b, "Vizibilitatea butonului", "float_alpha", 70, 15, 100, v -> v + "%", this::placeFloat);
        } else if (mode() == 2) {
            segmented(b, "Marginea", new String[]{"Dreapta", "Stânga", "Sus", "Jos"}, edge(), i -> {
                prefs.edit().putInt("bar_edge", i).apply();
                applyBarMode();
                rebuildPanel();
            });
            if (edge() == 3) b.addView(info("Jos se poate încurca cu glisarea Android pentru butoanele sistemului."));
            seek(b, "Grosimea buzei", "lip_mm", 2, 1, 5, v -> v + " mm", this::placeLip);
            seek(b, "Vizibilitatea buzei", "lip_alpha", 35, 0, 100, v -> v == 0 ? "invizibilă" : v + "%", this::placeLip);
            segmented(b, "Lungimea buzei", new String[]{"O treime", "Jumătate", "Toată"}, prefs.getInt("lip_len", 1), i -> {
                prefs.edit().putInt("lip_len", i).apply();
                placeLip();
            });
        }
        if (mode() != 0) seek(b, "Se ascunde după", "bar_autohide", 4, 2, 10, v -> v + " s", () -> {});

        // ---- Note 8
        section(b, "Note 8");
        LinearLayout row = new LinearLayout(this);
        row.addView(action("☀ Trezește", () -> sendCmd("K WAKE")), new LinearLayout.LayoutParams(0, -2, 1f));
        Button dim = action("🌙 Întunecă", null);
        styleSelected(dim, dimOn);
        dim.setOnClickListener(v -> { setDim(!dimOn); styleSelected(dim, dimOn); });
        row.addView(dim, new LinearLayout.LayoutParams(0, -2, 1f));
        b.addView(row);
        LinearLayout vol = new LinearLayout(this);
        vol.setGravity(Gravity.CENTER_VERTICAL);
        vol.addView(Ui.text(this, "Volum", 15), new LinearLayout.LayoutParams(0, -2, 1f));
        vol.addView(action("  −  ", () -> sendCmd("K VOLDOWN")));
        vol.addView(action("  +  ", () -> sendCmd("K VOLUP")));
        b.addView(vol);
        toggle(b, "🌙 Întunecă automat la conectare", "dim_auto", false, () -> {});

        // ---- Funcții
        section(b, "Funcții");
        toggle(b, "Indicator conexiune", "f_indicator", false, this::applyFeatures);
        toggle(b, "Zoom cu două degete", "f_zoom", false, this::applyFeatures);
        toggle(b, "Tastatură (⌨ în bară)", "f_keyboard", false, () -> { applyFeatures(); applyBarMode(); });
        toggle(b, "Clipboard comun", "f_clip", false, () -> {
            if (prefs.getBoolean("f_clip", false)) { sendCmd("CBON"); sendClipboardIfChanged(); }
        });
        toggle(b, "Muzica în notificare", "music_notif", false, () -> {
            if (prefs.getBoolean("music_notif", false)) {
                // Android 13+: fără permisiunea de notificări, notificarea nu apare deloc
                if (android.os.Build.VERSION.SDK_INT >= 33 && checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                        != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 7);
                }
                MusicService.start(this);
            } else MusicService.stop(this);
        });

        // ---- Altele
        section(b, "Altele");
        b.addView(action("Caută actualizări (acum v" + BuildInfo.version(this) + ")", () -> Updater.check(this, true)));
        Button upHost = action("Actualizează Note 8 de aici", () -> {
            sendCmd("UPD");
            Toast.makeText(this, "Note 8 descarcă versiunea nouă; confirmă instalarea pe ecranul lui (în imagine).",
                    Toast.LENGTH_LONG).show();
        });
        upHost.setEnabled(l != null);
        upHost.setAlpha(l != null ? 1f : 0.4f);
        b.addView(upHost);
        b.addView(action("Adaugă scurtătură pe ecranul principal", () -> MainActivity.pinClientShortcut(this)));
        b.addView(action("Jurnal", () -> App.showLog(this, "Jurnal (telefonul ăsta)", ClientLog.read(this), () -> ClientLog.clear(this))));
    }

    // ---- piese pentru panou

    private void section(LinearLayout b, String t) {
        TextView v = Ui.text(this, t, 13);
        v.setTextColor(Color.rgb(144, 202, 249));
        v.setAllCaps(true);
        v.setPadding(0, Ui.dp(this, 22), 0, Ui.dp(this, 4));
        b.addView(v);
    }

    private TextView info(String t) {
        TextView v = Ui.text(this, t, 13);
        v.setTextColor(Color.LTGRAY);
        v.setPadding(0, Ui.dp(this, 4), 0, Ui.dp(this, 4));
        return v;
    }

    private Button action(String t, Runnable r) {
        Button btn = new Button(this);
        btn.setText(t);
        btn.setAllCaps(false);
        btn.setTextSize(14);
        btn.setTextColor(Color.WHITE);
        styleSelected(btn, false);
        if (r != null) btn.setOnClickListener(v -> r.run());
        return btn;
    }

    private void styleSelected(Button btn, boolean on) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(on ? ACCENT : Color.rgb(52, 52, 62));
        bg.setCornerRadius(Ui.dp(this, 10));
        btn.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.setMargins(Ui.dp(this, 2), Ui.dp(this, 3), Ui.dp(this, 2), Ui.dp(this, 3));
        if (btn.getLayoutParams() == null) btn.setLayoutParams(lp);
    }

    /** Comutator real: arată starea și o schimbă pe loc, fără să închidă panoul. */
    private void toggle(LinearLayout b, String label, String key, boolean def, Runnable after) {
        android.widget.Switch sw = new android.widget.Switch(this);
        sw.setText(label);
        sw.setTextSize(15);
        sw.setTextColor(Color.WHITE);
        sw.setChecked(prefs.getBoolean(key, def));
        // pornit = șină verde + buton alb; oprit = gri (culorile temei ieșeau gri în ambele poziții)
        int[][] states = {{android.R.attr.state_checked}, {}};
        sw.setThumbTintList(new android.content.res.ColorStateList(states, new int[]{Color.WHITE, Color.rgb(158, 158, 158)}));
        // șina proprie (cea a temei e semi-transparentă și diferă de la telefon la telefon)
        android.graphics.drawable.StateListDrawable track = new android.graphics.drawable.StateListDrawable();
        track.addState(new int[]{android.R.attr.state_checked}, trackShape(ACCENT));
        track.addState(new int[]{}, trackShape(Color.rgb(58, 58, 68)));
        sw.setTrackDrawable(track);
        sw.setPadding(0, Ui.dp(this, 8), 0, Ui.dp(this, 8));
        sw.setOnCheckedChangeListener((v, on) -> {
            prefs.edit().putBoolean(key, on).apply();
            after.run();
        });
        b.addView(sw, new LinearLayout.LayoutParams(-1, -2));
    }

    private GradientDrawable trackShape(int color) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(Ui.dp(this, 8));
        g.setSize(Ui.dp(this, 38), Ui.dp(this, 16));
        return g;
    }

    /** Variante alăturate; cea aleasă e colorată. */
    private void segmented(LinearLayout b, String label, String[] opts, int sel, java.util.function.IntConsumer onSel) {
        TextView t = Ui.text(this, label, 15);
        t.setPadding(0, Ui.dp(this, 8), 0, Ui.dp(this, 2));
        b.addView(t);
        LinearLayout row = new LinearLayout(this);
        Button[] bs = new Button[opts.length];
        for (int i = 0; i < opts.length; i++) {
            Button btn = action(opts[i], null);
            btn.setTextSize(13);
            btn.setPadding(0, 0, 0, 0);
            styleSelected(btn, i == sel);
            final int idx = i;
            btn.setOnClickListener(v -> {
                for (int k = 0; k < bs.length; k++) styleSelected(bs[k], k == idx);
                onSel.accept(idx);
            });
            bs[i] = btn;
            row.addView(btn, new LinearLayout.LayoutParams(0, Ui.dp(this, 40), 1f));
        }
        b.addView(row);
    }

    private interface IntFmt { String f(int v); }

    /** Glisor care salvează și aplică imediat (vezi efectul pe loc). */
    private void seek(LinearLayout l, String title, String key, int def, int min, int max, IntFmt fmt, Runnable apply) {
        TextView t = Ui.text(this, "", 15);
        int v = prefs.getInt(key, def);
        t.setText(title + ": " + fmt.f(v));
        t.setPadding(0, Ui.dp(this, 10), 0, 0);
        SeekBar sb = new SeekBar(this);
        sb.setMax(max - min);
        sb.setProgress(v - min);
        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean u) {
                if (!u) return;
                t.setText(title + ": " + fmt.f(p + min));
                prefs.edit().putInt(key, p + min).apply();
                apply.run();
            }
            @Override public void onStartTrackingTouch(SeekBar s) {}
            @Override public void onStopTrackingTouch(SeekBar s) {}
        });
        l.addView(t);
        l.addView(sb);
    }

    private LinearLayout dialogBox() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        int p = Ui.dp(this, 20);
        l.setPadding(p, Ui.dp(this, 8), p, 0);
        return l;
    }

    private void askAddresses() {
        LinearLayout l = dialogBox();
        TextView t1 = new TextView(this);
        t1.setText("Acasă (Wi-Fi) — se găsește singură de obicei:");
        l.addView(t1);
        EditText home = new EditText(this);
        home.setInputType(InputType.TYPE_CLASS_PHONE);
        home.setHint("ex. 192.168.1.13");
        home.setText(prefs.getString("host", ""));
        l.addView(home);
        TextView t2 = new TextView(this);
        t2.setText("Tailscale (100.x.x.x) — o află singură după prima conectare de acasă, cu Tailscale pornit pe Note 8:");
        t2.setPadding(0, Ui.dp(this, 12), 0, 0);
        l.addView(t2);
        EditText ts = new EditText(this);
        ts.setInputType(InputType.TYPE_CLASS_PHONE);
        ts.setHint("ex. 100.101.102.103");
        ts.setText(prefs.getString("ts_host", ""));
        l.addView(ts);
        new AlertDialog.Builder(this)
                .setTitle("Adrese Note 8")
                .setView(l)
                .setPositiveButton("Salvează", (d, w) -> {
                    prefs.edit()
                            .putString("host", home.getText().toString().trim())
                            .putString("ts_host", ts.getText().toString().trim())
                            .apply();
                    closeLink();
                })
                .setNegativeButton("Renunță", null)
                .show();
    }

    private void askCode() {
        EditText et = new EditText(this);
        et.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        et.setHint("codul setat pe Note 8");
        et.setText(prefs.getString("pair_code", ""));
        LinearLayout l = dialogBox();
        l.addView(et);
        new AlertDialog.Builder(this)
                .setTitle("Cod de împerechere")
                .setMessage("Același cod ca pe Note 8 (ecranul de partajare → Cod de împerechere). Gol = fără cod.")
                .setView(l)
                .setPositiveButton("Salvează", (d, w) -> {
                    prefs.edit().putString("pair_code", et.getText().toString().trim()).apply();
                    askedCode = false;
                    closeLink();
                    rebuildPanel();
                })
                .setNegativeButton("Renunță", null)
                .show();
    }

    // ---------------------------------------------------------------- rețea

    /** Ascultă anunțul lui Note 8 pe Wi-Fi, ca adresa de acasă să se găsească singură. */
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
                    if (!msg.startsWith(Proto.BEACON)) continue;
                    lastBeaconAt = SystemClock.uptimeMillis();
                    String ip = p.getAddress().getHostAddress();
                    if (link == null && !Link.isTailscale(ip) && !ip.equals(prefs.getString("host", null))) {
                        prefs.edit().putString("host", ip).apply();
                        ClientLog.add(this, "Am găsit Note 8 pe Wi-Fi: " + ip);
                    }
                } catch (java.net.SocketTimeoutException ignored) {
                }
            }
        } catch (Exception ignored) {
        }
    }

    private void connectLoop() {
        String lastFail = null;
        while (active) {
            if (Link.candidates(this, true).isEmpty()) {
                SystemClock.sleep(500);
                continue;
            }
            Link l = null;
            boolean wasConnected = false;
            long wait = 1500;
            try {
                boolean homeFirst = SystemClock.uptimeMillis() - lastBeaconAt < 6000 || Link.onWifi(this);
                boolean fast = Link.responseMode(this);
                l = Link.open(this, homeFirst, hevcDecoder() ? "H hevc,avc" : "H avc", fast);
                sentFast = fast;
                link = l;
                wasConnected = true;
                lastFail = null;
                String how = l.viaTailscale ? "prin Tailscale" : "acasă (Wi-Fi)";
                ClientLog.add(this, "Conectat la " + l.address + " " + how + (fast ? ", prioritate Răspuns" : ""));
                setOverlay("Conectat " + how + ", aștept imaginea…");
                ui.post(this::rebuildPanel);
                shown = false;
                needKey = true;
                codecConfig = null;
                rttMs = -1;
                if (prefs.getBoolean("f_clip", false)) { sendCmd("CBON"); ui.post(this::sendClipboardIfChanged); }
                if (prefs.getBoolean("dim_auto", false) || dimOn) ui.post(() -> setDim(true));
                readLoop(l);
            } catch (Link.Failure f) {
                if (active) {
                    String m = f.getMessage();
                    if (!m.equals(lastFail)) ClientLog.add(this, m.replace("\n\n", " "));
                    lastFail = m;
                    boolean beacon = SystemClock.uptimeMillis() - lastBeaconAt < 6000;
                    if (f.needCode) {
                        setOverlay(m + "\n\nAtinge ⚙ → Cod de împerechere.");
                        if (!askedCode) { askedCode = true; ui.post(this::askCode); }
                        wait = 5000;
                    } else if (!f.retry) {
                        setOverlay(m);
                        wait = 5000;
                    } else if (!beacon && !Link.onWifi(this) && prefs.getString("ts_host", "").isEmpty()) {
                        setOverlay("Nu ești pe Wi-Fi-ul de acasă și nu știu adresa Tailscale a lui Note 8.\n\n"
                                + "Conectează-te o dată de acasă cu Tailscale pornit pe ambele, sau atinge ⚙ → Adrese.");
                    } else if (!beacon && Link.onWifi(this)) {
                        setOverlay("Note 8 nu partajează acum (sau nu e pe același Wi-Fi).\n\nPornește partajarea pe Note 8 sau atinge ⚙ → Adrese.");
                    } else {
                        setOverlay(m + "\nÎncerc din nou…\n\nAtinge ⚙ → Adrese ca să le schimbi.");
                    }
                }
            } catch (Exception e) {
                if (active && wasConnected) {
                    ClientLog.add(this, "Legătura a căzut: " + e.getClass().getSimpleName()
                            + (e.getMessage() != null ? " " + e.getMessage() : ""));
                    setOverlay("Legătura a căzut. Mă reconectez…");
                }
            } finally {
                link = null;
                if (l != null) l.close();
                releaseDecoder();
            }
            if (active) SystemClock.sleep(wasConnected ? 300 : wait);
        }
    }

    private void readLoop(Link l) throws Exception {
        DataInputStream in = l.in;
        byte[] buf = new byte[512 * 1024];
        while (active) {
            int len = in.readInt();
            bytesIn += 4;
            if (len == 0) continue;                       // semnal de viață
            if (len < 1 || len > 16 * 1024 * 1024) throw new java.io.IOException("pachet ciudat");
            byte type = in.readByte();
            int n = len - 1;
            if (buf.length < n) buf = new byte[n];
            in.readFully(buf, 0, n);
            bytesIn += len;
            if (type == Proto.T_FRAME) {
                sendCmd("A");                             // confirmare: Note 8 poate trimite mai departe
                boolean key = buf[0] == 1;
                if (decoder == null && !ensureDecoder()) { needKey = true; continue; }
                if (needKey && !key) continue;
                if (queue(buf, n, 0, 1)) needKey = false;
                else { needKey = true; sendCmd("R"); }
            } else if (type == Proto.T_FORMAT) {
                java.nio.ByteBuffer bb = java.nio.ByteBuffer.wrap(buf, 0, n);
                int fw = bb.getInt(), fh = bb.getInt();
                byte codec = bb.get();
                fmtMime = codec == Proto.CODEC_HEVC ? MediaFormat.MIMETYPE_VIDEO_HEVC : MediaFormat.MIMETYPE_VIDEO_AVC;
                codecConfig = null;
                releaseDecoder();
                needKey = true;
                decW = fw;
                decH = fh;
                ClientLog.add(this, "Video " + (codec == Proto.CODEC_HEVC ? "H.265" : "H.264") + " " + fw + "×" + fh);
                ui.post(() -> { frameW = fw; frameH = fh; fitVideo(); });
            } else if (type == Proto.T_CONFIG) {
                codecConfig = java.util.Arrays.copyOf(buf, n);
                if (decoder != null) queue(codecConfig, codecConfig.length, MediaCodec.BUFFER_FLAG_CODEC_CONFIG, 0);
            } else if (type == Proto.T_PONG) {
                try {
                    String s = new String(buf, 0, n, StandardCharsets.UTF_8);
                    rttMs = SystemClock.uptimeMillis() - Long.parseLong(s.substring(2).trim());
                } catch (Exception ignored) {}
            } else if (type == Proto.T_CLIP) {
                if (prefs.getBoolean("f_clip", false)) {
                    String t = new DataInputStream(new ByteArrayInputStream(buf, 0, n)).readUTF();
                    onClipFromHost(t);
                }
            } else if (type == Proto.T_REJECT) {
                throw Link.rejected(java.util.Arrays.copyOf(buf, n));
            }
            // 'M' (muzica) îl folosește notificarea, nu ecranul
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
            pts = 0;
            needKey = true;
            if (codecConfig != null) queue(codecConfig, codecConfig.length, MediaCodec.BUFFER_FLAG_CODEC_CONFIG, 0);
            sendCmd("R");                                         // vrem un cadru complet de la care să pornim
            new Thread(() -> renderLoop(c), "render").start();
            return true;
        } catch (Exception e) {
            ClientLog.add(this, "Decodorul video n-a pornit: " + e);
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
            ClientLog.add(this, "Eroare la decodare, repornesc decodorul: " + e.getClass().getSimpleName());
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
                    framesShown++;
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
        if (c != null) {
            try { c.stop(); } catch (Exception ignored) {}
            try { c.release(); } catch (Exception ignored) {}
        }
    }

    /** Dreptunghiul de bază: imaginea în centru, cu proporțiile ecranului Note 8. */
    private void fitVideo() {
        if (frameW == 0 || frameH == 0 || screen.getWidth() == 0) return;
        float vw = screen.getWidth(), vh = screen.getHeight();
        float scale = Math.min(vw / frameW, vh / frameH);
        bw = frameW * scale;
        bh = frameH * scale;
        bx = (vw - bw) / 2f;
        by = (vh - bh) / 2f;
        clampZoom();
        applyVideoRect();
    }

    private void clampZoom() {
        if (zoom <= 1.02f) { zoom = 1f; tx = 0; ty = 0; return; }
        tx = Math.max(bw - bw * zoom, Math.min(0, tx));
        ty = Math.max(bh - bh * zoom, Math.min(0, ty));
    }

    private void applyVideoRect() {
        if (bw == 0) return;
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) video.getLayoutParams();
        int w = Math.round(bw * zoom), h = Math.round(bh * zoom);
        int l = Math.round(bx + tx), t = Math.round(by + ty);
        if (lp.width != w || lp.height != h || lp.leftMargin != l || lp.topMargin != t) {
            lp.width = w;
            lp.height = h;
            lp.leftMargin = l;
            lp.topMargin = t;
            lp.gravity = Gravity.TOP | Gravity.START;
            video.setLayoutParams(lp);
        }
    }

    private void closeLink() {
        Link l = link;
        if (l != null) l.close();
    }

    private void sendCmd(String cmd) {
        ExecutorService ex = sender;
        if (ex == null || ex.isShutdown()) return;
        try {
            ex.execute(() -> {
                Link l = link;
                if (l != null) l.send(cmd);
            });
        } catch (Exception ignored) {}
    }

    // ---------------------------------------------------------------- atingere

    /** O atingere pe imagine -> coordonatele 0..1 ale ecranului Note 8 (ține cont de zoom). */
    private float[] toRemote(float x, float y) {
        if (frameW == 0 || frameH == 0 || bw == 0) return null;
        float w = bw * zoom, h = bh * zoom;
        float nx = (x - (bx + tx)) / w, ny = (y - (by + ty)) / h;
        return new float[]{Math.max(0, Math.min(1, nx)), Math.max(0, Math.min(1, ny)),
                (nx >= 0 && nx <= 1 && ny >= 0 && ny <= 1) ? 1 : 0};
    }

    private static String pt(String c, float[] p) {
        return String.format(Locale.US, "%s %.4f,%.4f", c, p[0], p[1]);
    }

    /** Cu zoom pornit, apăsarea pleacă după 60 ms: dacă vine al doilea deget, e zoom, nu atingere. */
    private final Runnable sendPendingDown = () -> {
        if (!downPending) return;
        downPending = false;
        startRemoteTouch(downX, downY);
    };

    private void startRemoteTouch(float x, float y) {
        float[] p = toRemote(x, y);
        if (p == null || p[2] == 0 || link == null) return;
        sendCmd(pt("D", p));
        lastRemote = p;
        lastX = x;
        lastY = y;
        lastMoveSent = SystemClock.uptimeMillis();
    }

    private void endRemoteTouch(float x, float y) {
        if (lastRemote == null) return;
        float[] p = toRemote(x, y);
        sendCmd(pt("U", p != null ? p : lastRemote));
        lastRemote = null;
    }

    private boolean onTouch(MotionEvent e) {
        if (mode() != 0 && barShown) scheduleBarHide();
        boolean zoomOn = prefs.getBoolean("f_zoom", false);
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                pinching = false;
                ignoreUntilUp = false;
                float[] p = toRemote(e.getX(), e.getY());
                if (p == null || p[2] == 0 || link == null) return true;
                if (zoomOn) {
                    downX = e.getX();
                    downY = e.getY();
                    downPending = true;
                    ui.postDelayed(sendPendingDown, 60);
                } else {
                    startRemoteTouch(e.getX(), e.getY());
                }
                return true;
            }
            case MotionEvent.ACTION_POINTER_DOWN: {
                if (!zoomOn || e.getPointerCount() != 2) return true;
                if (downPending) { downPending = false; ui.removeCallbacks(sendPendingDown); }
                if (lastRemote != null) endRemoteTouch(lastX, lastY);
                pinching = true;
                pinchSpan = span(e);
                pinchFx = (e.getX(0) + e.getX(1)) / 2f;
                pinchFy = (e.getY(0) + e.getY(1)) / 2f;
                return true;
            }
            case MotionEvent.ACTION_MOVE: {
                if (pinching && e.getPointerCount() >= 2) {
                    float sp = span(e);
                    float fx = (e.getX(0) + e.getX(1)) / 2f, fy = (e.getY(0) + e.getY(1)) / 2f;
                    float nz = Math.max(1f, Math.min(5f, zoom * (pinchSpan > 0 ? sp / pinchSpan : 1f)));
                    // punctul de sub degete rămâne pe loc, apoi mutăm cu cât s-au mutat degetele
                    float u = (fx - (bx + tx)) / zoom, v = (fy - (by + ty)) / zoom;
                    tx = fx - bx - u * nz + (fx - pinchFx);
                    ty = fy - by - v * nz + (fy - pinchFy);
                    zoom = nz;
                    clampZoom();
                    applyVideoRect();
                    pinchSpan = sp;
                    pinchFx = fx;
                    pinchFy = fy;
                    return true;
                }
                if (pinching || ignoreUntilUp) return true;
                if (downPending) {
                    if (Math.hypot(e.getX() - downX, e.getY() - downY) > ViewConfiguration.get(this).getScaledTouchSlop()) {
                        downPending = false;
                        ui.removeCallbacks(sendPendingDown);
                        startRemoteTouch(downX, downY);
                    } else return true;
                }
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
            case MotionEvent.ACTION_POINTER_UP:
                if (pinching) { pinching = false; ignoreUntilUp = true; }
                return true;
            case MotionEvent.ACTION_UP: {
                if (downPending) {
                    // atingere scurtă cu un deget: o trimitem acum ca apăsare + ridicare
                    downPending = false;
                    ui.removeCallbacks(sendPendingDown);
                    startRemoteTouch(downX, downY);
                }
                if (!pinching && !ignoreUntilUp) endRemoteTouch(e.getX(), e.getY());
                pinching = false;
                ignoreUntilUp = false;
                return true;
            }
            case MotionEvent.ACTION_CANCEL:
                downPending = false;
                ui.removeCallbacks(sendPendingDown);
                if (lastRemote != null) sendCmd(pt("U", lastRemote));
                lastRemote = null;
                pinching = false;
                return true;
            default:
                return true;
        }
    }

    private static float span(MotionEvent e) {
        return (float) Math.hypot(e.getX(0) - e.getX(1), e.getY(0) - e.getY(1));
    }

    // ---------------------------------------------------------------- butoanele de volum

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (link != null) {
            if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) { sendCmd("K VOLUP"); return true; }
            if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) { sendCmd("K VOLDOWN"); return true; }
        }
        return super.onKeyDown(keyCode, event);
    }
}
