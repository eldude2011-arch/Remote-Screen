package ro.eldude.remotescreen;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Application;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Build;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Raportul de cădere: dacă aplicația se închide brusc, eroarea se salvează
 * și e arătată la următoarea pornire, cu buton „Copiază”.
 */
public class App extends Application {

    private static final String CRASH = "cadere.txt";

    @Override
    public void onCreate() {
        super.onCreate();
        Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            try {
                StringWriter sw = new StringWriter();
                e.printStackTrace(new PrintWriter(sw));
                String report = "Remote Screen " + BuildInfo.version(this)
                        + " · " + Build.MANUFACTURER + " " + Build.MODEL + " · Android " + Build.VERSION.RELEASE
                        + "\n" + new SimpleDateFormat("dd.MM.yyyy HH:mm:ss", Locale.US).format(new Date())
                        + " · fir: " + t.getName() + "\n\n" + sw;
                Files.write(new File(getFilesDir(), CRASH).toPath(), report.getBytes(StandardCharsets.UTF_8));
                String first = String.valueOf(e);
                HostLog.add(this, "CĂDERE: " + first);
                HostLog.add(this, HostLog.CLIENT, "CĂDERE: " + first);
            } catch (Throwable ignored) {
            }
            if (prev != null) prev.uncaughtException(t, e);
        });
    }

    /** Dacă a fost o cădere de la ultima pornire, o arată (o singură dată). */
    static void showCrashIfAny(Activity a) {
        File f = new File(a.getFilesDir(), CRASH);
        if (!f.exists()) return;
        String report;
        try {
            report = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return;
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
        TextView tv = Ui.text(a, report, 11);
        tv.setTextIsSelectable(true);
        int p = Ui.dp(a, 16);
        tv.setPadding(p, p, p, p);
        ScrollView sv = new ScrollView(a);
        sv.addView(tv);
        new AlertDialog.Builder(a)
                .setTitle("Aplicația s-a închis brusc data trecută")
                .setMessage("Copiază raportul și trimite-l, ca să se poată repara.")
                .setView(sv)
                .setPositiveButton("Copiază", (d, w) -> copy(a, report))
                .setNegativeButton("Închide", null)
                .show();
    }

    static void copy(Context c, String text) {
        ClipboardManager cm = (ClipboardManager) c.getSystemService(Context.CLIPBOARD_SERVICE);
        cm.setPrimaryClip(ClipData.newPlainText("Remote Screen", text));
        Toast.makeText(c, "Copiat", Toast.LENGTH_SHORT).show();
    }

    /** Fereastra cu un jurnal: Copiază / Golește / Închide. */
    static void showLog(Activity a, String title, String text, Runnable clear) {
        TextView tv = Ui.text(a, text.isEmpty() ? "(jurnalul e gol)" : text, 12);
        tv.setTextIsSelectable(true);
        int p = Ui.dp(a, 16);
        tv.setPadding(p, p, p, p);
        ScrollView sv = new ScrollView(a);
        sv.addView(tv);
        sv.post(() -> sv.fullScroll(ScrollView.FOCUS_DOWN));
        new AlertDialog.Builder(a)
                .setTitle(title)
                .setView(sv)
                .setPositiveButton("Copiază", (d, w) -> copy(a, text))
                .setNeutralButton("Golește", (d, w) -> clear.run())
                .setNegativeButton("Închide", null)
                .show();
    }
}
