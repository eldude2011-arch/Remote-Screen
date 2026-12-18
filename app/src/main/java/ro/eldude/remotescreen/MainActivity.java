package ro.eldude.remotescreen;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Start screen: pick what this phone does. */
public class MainActivity extends Activity {

    static final String EXTRA_OPEN = "open";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // scurtătura de pe ecranul principal: direct la ecranul de control
        if ("client".equals(getIntent().getStringExtra(EXTRA_OPEN))) {
            startActivity(new Intent(this, ClientActivity.class));
            finish();
            return;
        }
        addLongPressShortcut();
        LinearLayout root = Ui.column(this);
        root.setGravity(Gravity.CENTER);

        TextView title = Ui.text(this, "Remote Screen", 28);
        title.setGravity(Gravity.CENTER);
        root.addView(title);

        TextView sub = Ui.text(this, "What should this phone do?", 16);
        sub.setGravity(Gravity.CENTER);
        sub.setTextColor(Color.LTGRAY);
        sub.setPadding(0, Ui.dp(this, 8), 0, Ui.dp(this, 32));
        root.addView(sub);

        Button control = Ui.button(this, "Control another phone");
        control.setOnClickListener(v -> startActivity(new Intent(this, ClientActivity.class)));
        root.addView(control);

        Button share = Ui.button(this, "Share this phone's screen\n(use on the Note 8)");
        share.setOnClickListener(v -> startActivity(new Intent(this, HostActivity.class)));
        root.addView(share);

        TextView ver = Ui.text(this, "v" + BuildInfo.version(this), 12);
        ver.setGravity(Gravity.CENTER);
        ver.setTextColor(Color.GRAY);
        ver.setPadding(0, Ui.dp(this, 32), 0, 0);
        root.addView(ver);

        setContentView(root);
        App.showCrashIfAny(this);
        Updater.check(this, false);
    }

    /** Ținând apăsat pe iconiță apare „Controlează Note 8”. */
    private void addLongPressShortcut() {
        try {
            android.content.pm.ShortcutManager sm = getSystemService(android.content.pm.ShortcutManager.class);
            sm.setDynamicShortcuts(java.util.Collections.singletonList(clientShortcut(this)));
        } catch (Exception ignored) {}
    }

    static android.content.pm.ShortcutInfo clientShortcut(android.content.Context c) {
        Intent i = new Intent(c, MainActivity.class)
                .setAction(Intent.ACTION_VIEW)
                .putExtra(EXTRA_OPEN, "client")
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK | Intent.FLAG_ACTIVITY_NEW_TASK);
        return new android.content.pm.ShortcutInfo.Builder(c, "control")
                .setShortLabel("Controlează Note 8")
                .setLongLabel("Controlează Note 8")
                .setIcon(android.graphics.drawable.Icon.createWithResource(c, R.drawable.ic_launcher))
                .setIntent(i)
                .build();
    }

    /** Pune scurtătura pe ecranul principal (Android întreabă unde). */
    static void pinClientShortcut(android.content.Context c) {
        try {
            android.content.pm.ShortcutManager sm = c.getSystemService(android.content.pm.ShortcutManager.class);
            if (sm.isRequestPinShortcutSupported()) sm.requestPinShortcut(clientShortcut(c), null);
            else android.widget.Toast.makeText(c, "Launcher-ul tău nu permite scurtături", android.widget.Toast.LENGTH_LONG).show();
        } catch (Exception e) {
            android.widget.Toast.makeText(c, "Nu pot adăuga scurtătura: " + e.getMessage(), android.widget.Toast.LENGTH_LONG).show();
        }
    }
}
