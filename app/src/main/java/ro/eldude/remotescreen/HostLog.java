package ro.eldude.remotescreen;

import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Jurnalele aplicației: unul pentru partajare (Note 8) și unul pentru control (telefonul tău).
 * HostLog.add / read / clear = jurnalul de pe Note 8; ClientLog = cel de pe telefonul tău.
 */
final class HostLog {
    private HostLog() {}

    static final String HOST = "jurnal.txt";
    static final String CLIENT = "jurnal_control.txt";
    private static final int MAX_LINES = 300;

    private static File file(Context c, String name) {
        return new File(c.getApplicationContext().getFilesDir(), name);
    }

    static void add(Context c, String msg) { add(c, HOST, msg); }
    static String read(Context c) { return read(c, HOST); }
    static void clear(Context c) { clear(c, HOST); }

    static synchronized void add(Context c, String name, String msg) {
        try {
            String line = new SimpleDateFormat("dd.MM HH:mm:ss", Locale.US).format(new Date()) + "  " + msg + "\n";
            File f = file(c, name);
            try (FileOutputStream o = new FileOutputStream(f, true)) {
                o.write(line.getBytes(StandardCharsets.UTF_8));
            }
            if (f.length() > 40_000) {
                List<String> lines = new ArrayList<>(Arrays.asList(read(c, name).split("\n")));
                List<String> keep = lines.subList(Math.max(0, lines.size() - MAX_LINES), lines.size());
                Files.write(f.toPath(), (String.join("\n", keep) + "\n").getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception ignored) {
        }
    }

    static synchronized String read(Context c, String name) {
        try {
            File f = file(c, name);
            if (!f.exists()) return "";
            return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    static synchronized void clear(Context c, String name) {
        //noinspection ResultOfMethodCallIgnored
        file(c, name).delete();
    }
}

/** Jurnalul de pe telefonul care controlează. */
final class ClientLog {
    private ClientLog() {}

    private static String last = "";

    /** Nu scrie de două ori la rând același mesaj (ex. reconectări repetate). */
    static void add(Context c, String msg) {
        synchronized (ClientLog.class) {
            if (msg.equals(last)) return;
            last = msg;
        }
        HostLog.add(c, HostLog.CLIENT, msg);
    }

    static String read(Context c) { return HostLog.read(c, HostLog.CLIENT); }
    static void clear(Context c) { HostLog.clear(c, HostLog.CLIENT); }
}
