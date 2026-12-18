package ro.eldude.remotescreen;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;

/**
 * Pe telefonul tău: notificarea cu melodia de pe Note 8 și ⏮ ⏯ ⏭, fără să deschizi ecranul.
 * Ține o legătură mică (fără video) cu Note 8; apare și pe ecranul de blocare.
 */
public class MusicService extends Service {

    static final String ACTION_STOP = "ro.eldude.remotescreen.MUSIC_STOP";
    private static final String CHANNEL = "music";

    static volatile boolean running = false;

    private final Handler main = new Handler(Looper.getMainLooper());
    private MediaSession session;
    private volatile boolean active = false;
    private volatile Link link;
    private String title = "Note 8", artist = "Mă conectez…", app = "";
    private int state = 3;

    static void start(Context c) {
        try {
            c.startForegroundService(new Intent(c, MusicService.class));
        } catch (Exception e) {
            ClientLog.add(c, "Notificarea cu muzica n-a pornit: " + e.getMessage());
        }
    }

    static void stop(Context c) {
        c.stopService(new Intent(c, MusicService.class));
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            Link.prefs(this).edit().putBoolean("music_notif", false).apply();
            ClientLog.add(this, "Notificarea cu muzica a fost închisă (o repornești din ⚙)");
            stopSelf();
            return START_NOT_STICKY;
        }
        if (intent != null && intent.getStringExtra("cmd") != null) {
            send("MC " + intent.getStringExtra("cmd"));
            return START_NOT_STICKY;
        }
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Muzica de pe Note 8",
                NotificationManager.IMPORTANCE_LOW));
        if (session == null) {
            session = new MediaSession(this, "RemoteScreenMusic");
            session.setCallback(new MediaSession.Callback() {
                @Override public void onPlay() { send("MC PLAY"); }
                @Override public void onPause() { send("MC PAUSE"); }
                @Override public void onSkipToNext() { send("MC NEXT"); }
                @Override public void onSkipToPrevious() { send("MC PREV"); }
            });
            session.setActive(true);
        }
        Notification n = build();
        if (Build.VERSION.SDK_INT >= 29) startForeground(2, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        else startForeground(2, n);
        if (!active) {
            active = true;
            running = true;
            new Thread(this::loop, "music").start();
        }
        return START_STICKY;
    }

    private void send(String cmd) {
        Link l = link;
        if (l == null) return;
        new Thread(() -> l.send(cmd), "music-send").start();
    }

    private void loop() {
        long wait = 2000;
        while (active) {
            Link l = null;
            try {
                l = Link.open(this, Link.onWifi(this), "O", false);
                link = l;
                wait = 2000;
                ClientLog.add(this, "Muzica: conectat la " + l.address + (l.viaTailscale ? " (Tailscale)" : ""));
                while (active) {
                    int len = l.in.readInt();
                    if (len == 0) continue;
                    if (len < 1 || len > 1 << 20) throw new java.io.IOException("pachet ciudat");
                    byte type = l.in.readByte();
                    byte[] b = new byte[len - 1];
                    l.in.readFully(b);
                    if (type == Proto.T_MEDIA) onMedia(b);
                    else if (type == Proto.T_REJECT) throw Link.rejected(b);
                }
            } catch (Link.Failure f) {
                ClientLog.add(this, "Muzica: " + f.getMessage());
                show("Note 8", f.getMessage().split("\n")[0], 3);
                if (!f.retry) wait = 60_000;          // cod / versiune: nu insistăm
            } catch (Exception e) {
                if (active) show("Note 8", "Legătura a căzut, mă reconectez…", 3);
            } finally {
                link = null;
                if (l != null) l.close();
            }
            if (active) {
                SystemClock.sleep(wait);
                wait = Math.min(wait * 2, 30_000);
            }
        }
    }

    private void onMedia(byte[] b) {
        try {
            DataInputStream d = new DataInputStream(new ByteArrayInputStream(b));
            int st = d.readByte();
            String t = d.readUTF(), a = d.readUTF(), ap = d.readUTF();
            if (st == 2) show("Note 8", "Pe Note 8 lipsește „Acces la notificări” pentru Remote Screen", 2);
            else if (st == 3) show("Note 8", "Nu se redă nimic", 3);
            else show(t.isEmpty() ? ap : t, a, st);
            app = ap;
        } catch (Exception ignored) {
        }
    }

    private void show(String t, String a, int st) {
        main.post(() -> {
            title = t;
            artist = a;
            state = st;
            if (session != null) {
                session.setMetadata(new MediaMetadata.Builder()
                        .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                        .putString(MediaMetadata.METADATA_KEY_ARTIST, artist)
                        .build());
                session.setPlaybackState(new PlaybackState.Builder()
                        .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE | PlaybackState.ACTION_PLAY_PAUSE
                                | PlaybackState.ACTION_SKIP_TO_NEXT | PlaybackState.ACTION_SKIP_TO_PREVIOUS)
                        .setState(state == 1 ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED,
                                PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1f)
                        .build());
            }
            if (active) getSystemService(NotificationManager.class).notify(2, build());
        });
    }

    private PendingIntent cmd(String c, int code) {
        return PendingIntent.getService(this, code,
                new Intent(this, MusicService.class).putExtra("cmd", c), PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    @SuppressWarnings("deprecation")
    private Notification build() {
        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, ClientActivity.class), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent close = PendingIntent.getService(this, 9,
                new Intent(this, MusicService.class).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle(title)
                .setContentText(artist)
                .setSubText(app.isEmpty() ? "Note 8" : "Note 8 · " + app)
                .setContentIntent(open)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .addAction(new Notification.Action.Builder(android.R.drawable.ic_media_previous, "Înapoi", cmd("PREV", 11)).build())
                .addAction(new Notification.Action.Builder(state == 1 ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play,
                        state == 1 ? "Pauză" : "Redă", cmd("TOGGLE", 12)).build())
                .addAction(new Notification.Action.Builder(android.R.drawable.ic_media_next, "Următoarea", cmd("NEXT", 13)).build())
                .addAction(new Notification.Action.Builder(android.R.drawable.ic_menu_close_clear_cancel, "Închide", close).build());
        if (session != null) {
            b.setStyle(new Notification.MediaStyle().setMediaSession(session.getSessionToken()).setShowActionsInCompactView(0, 1, 2));
        }
        return b.build();
    }

    @Override
    public void onDestroy() {
        active = false;
        running = false;
        Link l = link;
        if (l != null) l.close();
        if (session != null) session.release();
        session = null;
        super.onDestroy();
    }
}
