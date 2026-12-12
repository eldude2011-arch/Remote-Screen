package ro.eldude.remotescreen;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Collections;

/** Setup screen on the shared phone (the Note 8). */
public class HostActivity extends Activity {

    private static final int REQ_CAPTURE = 1;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private TextView ipText, a11yText, statusText;
    private Button a11yButton, startButton;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        LinearLayout root = Ui.column(this);

        root.addView(Ui.text(this, "Share this screen", 24));

        ipText = Ui.text(this, "", 18);
        ipText.setPadding(0, Ui.dp(this, 16), 0, Ui.dp(this, 16));
        root.addView(ipText);

        root.addView(Ui.text(this, "Step 1: allow taps", 18));
        a11yText = Ui.text(this, "", 14);
        a11yText.setTextColor(Color.LTGRAY);
        root.addView(a11yText);
        a11yButton = Ui.button(this, "Open Accessibility settings");
        a11yButton.setOnClickListener(v ->
                startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        root.addView(a11yButton);

        TextView s2 = Ui.text(this, "Step 2: start sharing", 18);
        s2.setPadding(0, Ui.dp(this, 16), 0, 0);
        root.addView(s2);
        startButton = Ui.button(this, "");
        startButton.setOnClickListener(v -> toggle());
        root.addView(startButton);

        statusText = Ui.text(this, "", 16);
        statusText.setPadding(0, Ui.dp(this, 8), 0, Ui.dp(this, 16));
        root.addView(statusText);

        TextView tips = Ui.text(this,
                "Tips:\n"
                + "• On the screen-capture prompt, tick \"Don't show again\" if offered.\n"
                + "• Set the screen lock to None or Swipe, so the screen opens without a PIN.\n"
                + "• You can turn the screen off; it wakes up (dimmed) when the other phone connects "
                + "and turns off again after you disconnect.\n"
                + "• Both phones must be on the same Wi-Fi.", 14);
        tips.setTextColor(Color.LTGRAY);
        root.addView(tips);

        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(Color.rgb(18, 18, 22));
        sv.addView(root);
        setContentView(sv);

        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 2);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh.run();
    }

    @Override
    protected void onPause() {
        super.onPause();
        handler.removeCallbacks(refresh);
    }

    private final Runnable refresh = new Runnable() {
        @Override public void run() {
            ipText.setText("This phone's address: " + localIp());
            boolean a11y = ControlService.isRunning();
            a11yText.setText(a11y
                    ? "✓ Remote Screen is allowed to tap."
                    : "Find \"Remote Screen\" under Installed services (or Downloaded apps) and turn it on.");
            a11yButton.setEnabled(!a11y);
            a11yButton.setAlpha(a11y ? 0.4f : 1f);
            startButton.setText(HostService.running ? "Stop sharing" : "Start sharing");
            statusText.setText("Status: " + HostService.status);
            handler.postDelayed(this, 1000);
        }
    };

    private void toggle() {
        if (HostService.running) {
            stopService(new Intent(this, HostService.class));
        } else {
            MediaProjectionManager mpm = getSystemService(MediaProjectionManager.class);
            startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE);
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_CAPTURE) return;
        if (resultCode != RESULT_OK || data == null) {
            HostService.status = "Screen capture permission was refused";
            return;
        }
        Intent i = new Intent(this, HostService.class)
                .putExtra(HostService.EXTRA_CODE, resultCode)
                .putExtra(HostService.EXTRA_DATA, data);
        startForegroundService(i);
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
        return "not on Wi-Fi";
    }
}
