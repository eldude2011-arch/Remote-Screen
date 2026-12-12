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

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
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
    }
}
