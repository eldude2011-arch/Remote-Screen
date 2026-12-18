package ro.eldude.remotescreen;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Color;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Collections;

/** Ecranul de pe telefonul partajat (Note 8). */
public class HostActivity extends Activity {

    /** Pornit automat (după oprire de sistem, repornirea telefonului…): cere captura și se ascunde. */
    static final String EXTRA_AUTO = "auto";

    private static final int REQ_CAPTURE = 1;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private TextView ipText, a11yText, batteryText, settingsText, statusText, notifText;
    private Button a11yButton, batteryButton, settingsButton, startButton, notifButton, codeButton;
    private boolean auto = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        LinearLayout root = Ui.column(this);

        root.addView(Ui.text(this, "Partajează acest ecran", 24));

        ipText = Ui.text(this, "", 18);
        ipText.setPadding(0, Ui.dp(this, 16), 0, Ui.dp(this, 16));
        root.addView(ipText);

        root.addView(step("Pasul 1: permite atingerile"));
        a11yText = hint();
        root.addView(a11yText);
        a11yButton = Ui.button(this, "Deschide setările de accesibilitate");
        a11yButton.setOnClickListener(v -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        root.addView(a11yButton);

        root.addView(step("Pasul 2: să nu fie închisă de economia de baterie"));
        batteryText = hint();
        root.addView(batteryText);
        batteryButton = Ui.button(this, "Permite să ruleze mereu");
        batteryButton.setOnClickListener(v -> askBattery());
        root.addView(batteryButton);

        root.addView(step("Pasul 3 (pentru 🌙): permite modificarea luminozității"));
        settingsText = hint();
        root.addView(settingsText);
        settingsButton = Ui.button(this, "Permite modificarea setărilor");
        settingsButton.setOnClickListener(v -> {
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:" + getPackageName())));
            } catch (Exception ignored) {}
        });
        root.addView(settingsButton);

        root.addView(step("Opțional: controlul muzicii din notificare"));
        notifText = hint();
        root.addView(notifText);
        notifButton = Ui.button(this, "Deschide „Acces la notificări”");
        notifButton.setOnClickListener(v -> {
            try {
                startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS));
            } catch (Exception ignored) {}
        });
        root.addView(notifButton);

        root.addView(step("Opțional: cod de împerechere"));
        TextView codeHint = hint();
        codeHint.setText("Fără cod, orice telefon de pe Wi-Fi-ul tău care are aplicația se poate conecta. "
                + "Cu cod, doar cele pe care l-ai scris (în ⚙ → Cod de împerechere).");
        root.addView(codeHint);
        codeButton = Ui.button(this, "");
        codeButton.setOnClickListener(v -> askCode());
        root.addView(codeButton);

        root.addView(step("Pasul 4: pornește partajarea"));
        startButton = Ui.button(this, "");
        startButton.setOnClickListener(v -> toggle());
        root.addView(startButton);

        statusText = Ui.text(this, "", 16);
        statusText.setPadding(0, Ui.dp(this, 8), 0, Ui.dp(this, 8));
        root.addView(statusText);

        Button upd = Ui.button(this, "Caută actualizări (acum: v" + BuildInfo.version(this) + ")");
        upd.setOnClickListener(v -> Updater.check(this, true));
        root.addView(upd);

        Button log = Ui.button(this, "Jurnal (când și de ce s-a oprit)");
        log.setOnClickListener(v -> App.showLog(this, "Jurnal Note 8", HostLog.read(this), () -> HostLog.clear(this)));
        root.addView(log);

        TextView tips = Ui.text(this,
                "Sfaturi:\n"
                + "• La permisiunea de captură bifează „Nu mai afișa”: așa repornește singură, fără să atingi telefonul.\n"
                + "• Samsung: Setări → Îngrijire dispozitiv → Baterie → Limite utilizare în fundal → "
                + "„Aplicații care nu intră niciodată în repaus” → adaugă Remote Screen.\n"
                + "• În lista aplicațiilor recente, atinge iconița Remote Screen → „Blochează aplicația”.\n"
                + "• Pune blocarea ecranului pe „Fără” sau „Glisare”, ca să se deschidă fără PIN.\n"
                + "• Poți stinge ecranul; se aprinde (estompat) când se conectează celălalt telefon.\n"
                + "• Ambele telefoane trebuie să fie pe același Wi-Fi.", 14);
        tips.setTextColor(Color.LTGRAY);
        tips.setPadding(0, Ui.dp(this, 12), 0, 0);
        root.addView(tips);

        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(Color.rgb(18, 18, 22));
        sv.addView(root);
        setContentView(sv);

        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 2);
        }
        handleAuto(getIntent());
        App.showCrashIfAny(this);
    }

    private void askCode() {
        android.widget.EditText et = new android.widget.EditText(this);
        et.setInputType(android.text.InputType.TYPE_CLASS_NUMBER | android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        et.setHint("ex. 4827 (gol = fără cod)");
        et.setText(getSharedPreferences("host", MODE_PRIVATE).getString("pair_code", ""));
        new AlertDialog.Builder(this)
                .setTitle("Cod de împerechere")
                .setMessage("Scrie același cod pe telefonul cu care controlezi (⚙ → Cod de împerechere).")
                .setView(et)
                .setPositiveButton("Salvează", (d, w) -> {
                    String c = et.getText().toString().trim();
                    getSharedPreferences("host", MODE_PRIVATE).edit().putString("pair_code", c).apply();
                    HostLog.add(this, c.isEmpty() ? "Codul de împerechere a fost scos" : "Cod de împerechere setat");
                })
                .setNegativeButton("Renunță", null)
                .show();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handleAuto(intent);
    }

    private void handleAuto(Intent i) {
        if (i == null || i.getStringExtra(EXTRA_AUTO) == null) return;
        auto = true;
        if (!HostService.running) requestCapture();
        else finishAuto();
    }

    private void finishAuto() {
        auto = false;
        moveTaskToBack(true);
    }

    private TextView step(String s) {
        TextView t = Ui.text(this, s, 18);
        t.setPadding(0, Ui.dp(this, 16), 0, 0);
        return t;
    }

    private TextView hint() {
        TextView t = Ui.text(this, "", 14);
        t.setTextColor(Color.LTGRAY);
        return t;
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh.run();
        if (!auto) Updater.check(this, false);
    }

    @Override
    protected void onPause() {
        super.onPause();
        handler.removeCallbacks(refresh);
    }

    private boolean batteryOk() {
        PowerManager pm = getSystemService(PowerManager.class);
        return pm.isIgnoringBatteryOptimizations(getPackageName());
    }

    private void askBattery() {
        try {
            startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName())));
        } catch (Exception e) {
            startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
        }
    }

    private static void mark(Button b, boolean done) {
        b.setEnabled(!done);
        b.setAlpha(done ? 0.4f : 1f);
    }

    private final Runnable refresh = new Runnable() {
        @Override public void run() {
            String ts = HostService.tailscaleIp();
            ipText.setText("Adresa acestui telefon: " + localIp()
                    + (ts.isEmpty() ? "\nTailscale: oprit" : "\nAdresa Tailscale: " + ts));
            boolean na = MediaWatcher.hasAccess(HostActivity.this);
            notifText.setText(na ? "✓ Celălalt telefon poate vedea melodia și da ⏮ ⏯ ⏭."
                    : "Activează „Remote Screen” în lista care se deschide. Nu citește notificările, doar playerul.");
            mark(notifButton, na);
            String code = getSharedPreferences("host", MODE_PRIVATE).getString("pair_code", "");
            codeButton.setText(code.isEmpty() ? "Setează un cod (acum: fără cod)" : "Schimbă codul (acum: setat)");
            boolean a11y = ControlService.isRunning();
            a11yText.setText(a11y
                    ? "✓ Remote Screen are voie să atingă ecranul. (Dacă tastatura nu scrie, oprește-l și pornește-l din nou.)"
                    : "Caută „Remote Screen” la Servicii instalate (sau Aplicații descărcate) și pornește-l.");
            mark(a11yButton, a11y);
            boolean bat = batteryOk();
            batteryText.setText(bat
                    ? "✓ Nu e oprită de optimizarea bateriei. Pe Samsung vezi și sfaturile de jos."
                    : "Altfel Android o închide după un timp și trebuie pornită din nou.");
            mark(batteryButton, bat);
            boolean ws = Settings.System.canWrite(HostActivity.this);
            settingsText.setText(ws
                    ? "✓ Poate pune ecranul la luminozitate minimă cât timp e controlat."
                    : "Activează „Remote Screen” în lista care se deschide.");
            mark(settingsButton, ws);
            startButton.setText(HostService.running ? "Oprește partajarea" : "Pornește partajarea");
            statusText.setText("Stare: " + HostService.status);
            handler.postDelayed(this, 1000);
        }
    };

    private void toggle() {
        if (HostService.running) {
            HostService.userStopping = true;
            AutoStart.setWanted(this, false);
            stopService(new Intent(this, HostService.class));
        } else {
            requestCapture();
        }
    }

    private void requestCapture() {
        MediaProjectionManager mpm = getSystemService(MediaProjectionManager.class);
        try {
            startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE);
        } catch (Exception e) {
            HostLog.add(this, "Nu pot cere captura: " + e.getMessage());
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_CAPTURE) return;
        if (resultCode != RESULT_OK || data == null) {
            HostService.status = "Permisiunea de captură a fost refuzată";
            HostLog.add(this, auto ? "Repornirea automată a fost refuzată (nu e bifat „Nu mai afișa”?)"
                    : "Permisiunea de captură a fost refuzată");
            auto = false;
            return;
        }
        Intent i = new Intent(this, HostService.class)
                .putExtra(HostService.EXTRA_CODE, resultCode)
                .putExtra(HostService.EXTRA_DATA, data);
        startForegroundService(i);
        if (auto) finishAuto();
    }

    static String localIp() {
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a instanceof Inet4Address && !a.isLoopbackAddress()) {
                        String name = ni.getName();
                        if (name.startsWith("wlan") || name.startsWith("eth") || name.startsWith("ap")) {
                            return a.getHostAddress();
                        }
                    }
                }
            }
        } catch (Exception ignored) {}
        return "nu e pe Wi-Fi";
    }
}
