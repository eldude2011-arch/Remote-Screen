package ro.eldude.remotescreen;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;

/**
 * Ține partajarea pornită pe Note 8: o repornește după ce sistemul o închide,
 * după repornirea telefonului și după o actualizare a aplicației.
 * Pe Android 9, dacă la permisiunea de captură ai bifat „Nu mai afișa”,
 * repornirea se face fără nicio atingere pe Note 8.
 */
public class AutoStart extends BroadcastReceiver {

    private static final String ACTION_RESTART = "ro.eldude.remotescreen.RESTART";
    private static final String ACTION_WATCHDOG = "ro.eldude.remotescreen.WATCHDOG";
    private static final long WATCHDOG_MS = 15 * 60 * 1000L;

    /** Ai pornit partajarea și n-ai oprit-o tu. */
    static boolean wanted(Context c) {
        return c.getSharedPreferences("host", Context.MODE_PRIVATE).getBoolean("wanted", false);
    }

    static void setWanted(Context c, boolean on) {
        c.getSharedPreferences("host", Context.MODE_PRIVATE).edit().putBoolean("wanted", on).apply();
    }

    /** Deschide ecranul de partajare care cere imediat captura (fără atingere, dacă e bifat „Nu mai afișa”). */
    static void requestCapture(Context c, String why) {
        if (!wanted(c) || HostService.running) return;
        HostLog.add(c, "Repornesc partajarea (" + why + ")");
        try {
            c.startActivity(new Intent(c, HostActivity.class)
                    .putExtra(HostActivity.EXTRA_AUTO, why)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP));
        } catch (Exception e) {
            HostLog.add(c, "Nu pot reporni: " + e.getMessage());
        }
    }

    private static PendingIntent pi(Context c, String action, int code) {
        return PendingIntent.getBroadcast(c, code, new Intent(c, AutoStart.class).setAction(action),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    /** Repornire peste [ms], după ce serviciul a fost închis de sistem. */
    static void scheduleRestart(Context c, long ms) {
        AlarmManager am = c.getSystemService(AlarmManager.class);
        am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + ms, pi(c, ACTION_RESTART, 1));
    }

    /** Verificare la 15 minute: dacă partajarea ar trebui să meargă și nu merge, o repornim. */
    static void scheduleWatchdog(Context c) {
        AlarmManager am = c.getSystemService(AlarmManager.class);
        am.setInexactRepeating(AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + WATCHDOG_MS, WATCHDOG_MS, pi(c, ACTION_WATCHDOG, 2));
    }

    @Override
    public void onReceive(Context c, Intent intent) {
        String a = intent.getAction();
        if (a == null || !wanted(c)) return;
        switch (a) {
            case Intent.ACTION_BOOT_COMPLETED:
                HostLog.add(c, "Telefonul a pornit");
                requestCapture(c, "după repornirea telefonului");
                break;
            case Intent.ACTION_MY_PACKAGE_REPLACED:
                HostLog.add(c, "Aplicația a fost actualizată");
                requestCapture(c, "după actualizare");
                break;
            case ACTION_RESTART:
                requestCapture(c, "după oprirea de către sistem");
                break;
            case ACTION_WATCHDOG:
                if (!HostService.running) {
                    HostLog.add(c, "Verificare: partajarea nu mergea");
                    requestCapture(c, "verificarea de 15 minute");
                }
                break;
            default:
                break;
        }
    }
}
