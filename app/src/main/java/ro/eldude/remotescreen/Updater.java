package ro.eldude.remotescreen;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInstaller;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Actualizare din aplicație: caută pe GitHub (Releases) o versiune mai nouă, o descarcă
 * și deschide instalarea; tu doar confirmi. Merge pe ambele telefoane; pe Note 8 se poate
 * porni și de pe telefonul tău (comanda "UPD").
 */
final class Updater {
    private Updater() {}

    static final String REPO = "eldude2011-arch/Remote-Screen";
    private static final long CHECK_EVERY_MS = 6 * 60 * 60 * 1000L;
    private static final Handler main = new Handler(Looper.getMainLooper());

    /** Ce a găsit pe GitHub. */
    static final class Release {
        final String version, url;
        final long size;
        Release(String v, String u, long sz) { version = v; url = u; size = sz; }
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("update", Context.MODE_PRIVATE);
    }

    /** Ultima versiune publicată (null dacă nu se poate afla). Rulează pe un fir de fundal. */
    static Release latest() throws Exception {
        HttpURLConnection h = (HttpURLConnection) new URL("https://api.github.com/repos/" + REPO + "/releases/latest").openConnection();
        h.setConnectTimeout(8000);
        h.setReadTimeout(8000);
        h.setRequestProperty("Accept", "application/vnd.github+json");
        try (InputStream in = h.getInputStream()) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] b = new byte[8192];
            int n;
            while ((n = in.read(b)) > 0) bo.write(b, 0, n);
            JSONObject j = new JSONObject(bo.toString("UTF-8"));
            String tag = j.getString("tag_name").replaceFirst("^v", "");
            JSONArray assets = j.getJSONArray("assets");
            for (int i = 0; i < assets.length(); i++) {
                JSONObject a = assets.getJSONObject(i);
                if (a.getString("name").endsWith(".apk"))
                    return new Release(tag, a.getString("browser_download_url"), a.optLong("size", 0));
            }
            return null;
        } finally {
            h.disconnect();
        }
    }

    /** 0.10 > 0.9 > 0.4.1 > 0.4 */
    static int compare(String a, String b) {
        String[] x = a.split("[.\\-]"), y = b.split("[.\\-]");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            int p = i < x.length ? num(x[i]) : 0, q = i < y.length ? num(y[i]) : 0;
            if (p != q) return Integer.compare(p, q);
        }
        return 0;
    }

    private static int num(String s) {
        try { return Integer.parseInt(s.replaceAll("\\D", "")); } catch (Exception e) { return 0; }
    }

    /**
     * Verifică (cel mult o dată la 6 ore, sau oricând dacă [manual]) și, dacă e ceva nou,
     * întreabă „Actualizează?”.
     */
    static void check(Activity a, boolean manual) {
        SharedPreferences p = prefs(a);
        long now = System.currentTimeMillis();
        if (!manual && now - p.getLong("last_check", 0) < CHECK_EVERY_MS) return;
        p.edit().putLong("last_check", now).apply();
        if (manual) Toast.makeText(a, "Caut versiuni noi…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            Release r;
            try {
                r = latest();
            } catch (Exception e) {
                if (manual) main.post(() -> Toast.makeText(a, "Nu pot verifica acum (fără internet?)", Toast.LENGTH_LONG).show());
                return;
            }
            String mine = BuildInfo.version(a);
            if (r == null || compare(r.version, mine) <= 0) {
                if (manual) main.post(() -> Toast.makeText(a, "Ai ultima versiune (" + mine + ")", Toast.LENGTH_SHORT).show());
                return;
            }
            main.post(() -> {
                if (a.isFinishing()) return;
                new AlertDialog.Builder(a)
                        .setTitle("Versiune nouă: " + r.version)
                        .setMessage("Ai " + mine + ". Actualizezi acum?\n\nNu uita: pune aceeași versiune și pe celălalt telefon.")
                        .setPositiveButton("Actualizează", (d, w) -> downloadWithProgress(a, r))
                        .setNegativeButton("Mai târziu", null)
                        .show();
            });
        }, "update-check").start();
    }

    private static void downloadWithProgress(Activity a, Release r) {
        if (!canInstall(a)) {
            askInstallPermission(a);
            return;
        }
        ProgressBar bar = new ProgressBar(a, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);
        TextView t = new TextView(a);
        t.setText("Descarc " + r.version + "…");
        LinearLayout l = new LinearLayout(a);
        l.setOrientation(LinearLayout.VERTICAL);
        int pad = Ui.dp(a, 20);
        l.setPadding(pad, pad, pad, 0);
        l.addView(t);
        l.addView(bar);
        AlertDialog d = new AlertDialog.Builder(a).setTitle("Actualizare").setView(l).setCancelable(false).show();
        new Thread(() -> {
            try {
                File f = download(a, r, pct -> main.post(() -> bar.setProgress(pct)));
                main.post(d::dismiss);
                install(a, f);
            } catch (Exception e) {
                main.post(() -> {
                    d.dismiss();
                    Toast.makeText(a, "Descărcarea n-a mers: " + e.getMessage(), Toast.LENGTH_LONG).show();
                });
            }
        }, "update-download").start();
    }

    interface Progress { void on(int pct); }

    static File download(Context c, Release r, Progress progress) throws Exception {
        File f = new File(c.getCacheDir(), "update.apk");
        HttpURLConnection h = (HttpURLConnection) new URL(r.url).openConnection();
        h.setConnectTimeout(10000);
        h.setReadTimeout(20000);
        h.setInstanceFollowRedirects(true);
        long total = h.getContentLengthLong();
        try (InputStream in = h.getInputStream(); OutputStream out = new FileOutputStream(f)) {
            byte[] b = new byte[64 * 1024];
            long done = 0;
            int n, last = -1;
            while ((n = in.read(b)) > 0) {
                out.write(b, 0, n);
                done += n;
                if (total > 0 && progress != null) {
                    int pct = (int) (done * 100 / total);
                    if (pct != last) { last = pct; progress.on(pct); }
                }
            }
        } finally {
            h.disconnect();
        }
        // trebuie să aibă exact mărimea anunțată de GitHub, altfel e o descărcare întreruptă
        if (r.size > 0 ? f.length() != r.size : f.length() < 20_000) throw new Exception("fișier incomplet");
        return f;
    }

    static boolean canInstall(Context c) {
        return c.getPackageManager().canRequestPackageInstalls();
    }

    /** Android cere o singură dată: „Permite instalarea din această sursă” pentru Remote Screen. */
    static void askInstallPermission(Context c) {
        Toast.makeText(c, "Permite „Instalare aplicații necunoscute” pentru Remote Screen, apoi încearcă din nou.",
                Toast.LENGTH_LONG).show();
        try {
            c.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + c.getPackageName()))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Exception ignored) {}
    }

    /** Dă APK-ul instalatorului Android; acesta arată fereastra „Actualizezi aplicația?”. */
    static void install(Context c, File apk) throws Exception {
        PackageInstaller pi = c.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(c.getPackageName());
        int id = pi.createSession(params);
        try (PackageInstaller.Session s = pi.openSession(id)) {
            try (InputStream in = new FileInputStream(apk); OutputStream out = s.openWrite("app.apk", 0, apk.length())) {
                byte[] b = new byte[64 * 1024];
                int n;
                while ((n = in.read(b)) > 0) out.write(b, 0, n);
                s.fsync(out);
            }
            int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
            PendingIntent pIntent = PendingIntent.getBroadcast(c, id,
                    new Intent(c, Receiver.class).setAction("ro.eldude.remotescreen.INSTALL"), flags);
            s.commit(pIntent.getIntentSender());
        }
    }

    /** Pe Note 8, cerut de pe telefonul tău: descarcă și deschide instalarea pe ecranul lui. */
    static void updateHost(Context c) {
        new Thread(() -> {
            try {
                Release r = latest();
                String mine = BuildInfo.version(c);
                if (r == null || compare(r.version, mine) <= 0) {
                    HostLog.add(c, "Actualizare cerută: Note 8 are deja ultima versiune (" + mine + ")");
                    return;
                }
                if (!canInstall(c)) {
                    HostLog.add(c, "Actualizare: lipsește permisiunea „Instalare aplicații necunoscute” — o deschid pe ecran");
                    main.post(() -> askInstallPermission(c));
                    return;
                }
                HostLog.add(c, "Descarc versiunea " + r.version + "…");
                File f = download(c, r, null);
                HostLog.add(c, "Pornesc instalarea " + r.version + " (confirmă pe ecran)");
                install(c, f);
            } catch (Exception e) {
                HostLog.add(c, "Actualizarea n-a mers: " + e.getMessage());
            }
        }, "update-host").start();
    }

    /** Răspunsul instalatorului: cere confirmarea ta sau spune ce n-a mers. */
    public static class Receiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context c, Intent i) {
            int st = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
            if (st == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                Intent confirm = i.getParcelableExtra(Intent.EXTRA_INTENT);
                if (confirm != null) {
                    confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    try { c.startActivity(confirm); } catch (Exception ignored) {}
                }
            } else if (st != PackageInstaller.STATUS_SUCCESS) {
                String msg = i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
                HostLog.add(c, "Instalarea n-a mers: " + msg);
                HostLog.add(c, HostLog.CLIENT, "Instalarea n-a mers: " + msg);
                Toast.makeText(c, "Instalarea n-a mers: " + msg, Toast.LENGTH_LONG).show();
            }
        }
    }
}
