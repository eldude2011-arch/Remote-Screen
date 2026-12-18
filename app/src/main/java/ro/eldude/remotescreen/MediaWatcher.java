package ro.eldude.remotescreen;

import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.util.List;

/**
 * Pe Note 8: urmărește ce redă YouTube Music (sau orice player) și execută ⏮ ⏯ ⏭.
 * Are nevoie de „Acces la notificări” pentru Remote Screen (așa permite Android citirea playerelor).
 */
final class MediaWatcher {

    interface Listener { void onChanged(byte[] packet); }

    private final Context ctx;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private MediaSessionManager msm;
    private MediaController current;
    private byte[] last = new byte[0];
    private boolean started = false;

    private final MediaSessionManager.OnActiveSessionsChangedListener sessions = list -> pick(list);

    private final MediaController.Callback cb = new MediaController.Callback() {
        @Override public void onPlaybackStateChanged(PlaybackState state) { publish(); }
        @Override public void onMetadataChanged(MediaMetadata metadata) { publish(); }
        @Override public void onSessionDestroyed() { refresh(); }
    };

    MediaWatcher(Context c, Listener l) {
        ctx = c.getApplicationContext();
        listener = l;
    }

    static boolean hasAccess(Context c) {
        String flat = Settings.Secure.getString(c.getContentResolver(), "enabled_notification_listeners");
        return flat != null && flat.contains(c.getPackageName());
    }

    private ComponentName component() {
        return new ComponentName(ctx, NotifListener.class);
    }

    void start() {
        main.post(() -> {
            started = true;
            msm = (MediaSessionManager) ctx.getSystemService(Context.MEDIA_SESSION_SERVICE);
            refresh();
            // accesul poate fi dat după ce a pornit partajarea: verificăm din când în când
            main.postDelayed(retry, 10_000);
        });
    }

    private final Runnable retry = new Runnable() {
        @Override public void run() {
            if (!started) return;
            if (current == null) refresh();
            main.postDelayed(this, 10_000);
        }
    };

    private boolean listening = false;

    private void refresh() {
        if (!started || msm == null) return;
        if (!hasAccess(ctx)) {
            setCurrent(null);
            publish();
            return;
        }
        try {
            if (!listening) {
                msm.addOnActiveSessionsChangedListener(sessions, component(), main);
                listening = true;
            }
            pick(msm.getActiveSessions(component()));
        } catch (SecurityException e) {
            setCurrent(null);
            publish();
        }
    }

    /** Alegem playerul care redă acum; altfel primul din listă. */
    private void pick(List<MediaController> list) {
        MediaController best = null;
        if (list != null) {
            for (MediaController m : list) {
                PlaybackState st = m.getPlaybackState();
                if (st != null && st.getState() == PlaybackState.STATE_PLAYING) { best = m; break; }
            }
            if (best == null && !list.isEmpty()) best = list.get(0);
        }
        setCurrent(best);
        publish();
    }

    private void setCurrent(MediaController m) {
        if (current != null) try { current.unregisterCallback(cb); } catch (Exception ignored) {}
        current = m;
        if (m != null) m.registerCallback(cb, main);
    }

    /** Pachetul 'M' pentru telefoane: stare, titlu, artist, aplicație. */
    byte[] packet() {
        return last.length > 0 ? last : build();
    }

    private byte[] build() {
        byte state;
        String title = "", artist = "", app = "";
        MediaController m = current;
        if (!hasAccess(ctx)) state = 2;
        else if (m == null) state = 3;
        else {
            PlaybackState st = m.getPlaybackState();
            state = (byte) (st != null && st.getState() == PlaybackState.STATE_PLAYING ? 1 : 0);
            MediaMetadata md = m.getMetadata();
            if (md != null) {
                title = nz(md.getString(MediaMetadata.METADATA_KEY_TITLE));
                artist = nz(md.getString(MediaMetadata.METADATA_KEY_ARTIST));
                if (artist.isEmpty()) artist = nz(md.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST));
            }
            app = appName(m.getPackageName());
        }
        try {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            DataOutputStream d = new DataOutputStream(bo);
            d.writeByte(state);
            d.writeUTF(cut(title));
            d.writeUTF(cut(artist));
            d.writeUTF(cut(app));
            return bo.toByteArray();
        } catch (Exception e) {
            return new byte[]{3, 0, 0, 0, 0, 0, 0};
        }
    }

    private void publish() {
        byte[] p = build();
        if (java.util.Arrays.equals(p, last)) return;
        last = p;
        listener.onChanged(p);
    }

    void command(String c) {
        MediaController m = current;
        if (m == null) { refresh(); m = current; }
        if (m == null) return;
        MediaController.TransportControls t = m.getTransportControls();
        PlaybackState st = m.getPlaybackState();
        boolean playing = st != null && st.getState() == PlaybackState.STATE_PLAYING;
        switch (c) {
            case "TOGGLE": if (playing) t.pause(); else t.play(); break;
            case "PLAY": t.play(); break;
            case "PAUSE": t.pause(); break;
            case "NEXT": t.skipToNext(); break;
            case "PREV": t.skipToPrevious(); break;
            default: break;
        }
    }

    void stop() {
        main.post(() -> {
            started = false;
            main.removeCallbacks(retry);
            setCurrent(null);
            if (listening && msm != null) try { msm.removeOnActiveSessionsChangedListener(sessions); } catch (Exception ignored) {}
            listening = false;
        });
    }

    private String appName(String pkg) {
        try {
            PackageManager pm = ctx.getPackageManager();
            return pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString();
        } catch (Exception e) {
            return pkg;
        }
    }

    private static String nz(String s) { return s == null ? "" : s; }
    private static String cut(String s) { return s.length() > 200 ? s.substring(0, 200) : s; }
}
