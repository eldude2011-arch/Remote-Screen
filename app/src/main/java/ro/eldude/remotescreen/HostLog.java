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

/** Jurnalul de pe Note 8: când pornește / se oprește partajarea și de ce. */
final class HostLog {
    private HostLog() {}

    private static final int MAX_LINES = 300;

    private static File file(Context c) {
        return new File(c.getApplicationContext().getFilesDir(), "jurnal.txt");
    }

    static synchronized void add(Context c, String msg) {
        try {
            String line = new SimpleDateFormat("dd.MM HH:mm:ss", Locale.US).format(new Date()) + "  " + msg + "\n";
            File f = file(c);
            try (FileOutputStream o = new FileOutputStream(f, true)) {
                o.write(line.getBytes(StandardCharsets.UTF_8));
            }
            if (f.length() > 40_000) {
                List<String> lines = new ArrayList<>(Arrays.asList(read(c).split("\n")));
                List<String> keep = lines.subList(Math.max(0, lines.size() - MAX_LINES), lines.size());
                Files.write(f.toPath(), (String.join("\n", keep) + "\n").getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception ignored) {
        }
    }

    static synchronized String read(Context c) {
        try {
            File f = file(c);
            if (!f.exists()) return "";
            return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    static synchronized void clear(Context c) {
        //noinspection ResultOfMethodCallIgnored
        file(c).delete();
    }
}
